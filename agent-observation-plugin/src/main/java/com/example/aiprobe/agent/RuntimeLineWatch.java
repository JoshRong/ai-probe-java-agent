package com.example.aiprobe.agent;

import com.example.aiprobe.agent.WatchRules.Candidate;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.apache.skywalking.apm.agent.core.logging.api.ILog;
import org.apache.skywalking.apm.agent.core.logging.api.LogManager;

final class RuntimeLineWatch implements ClassFileTransformer {
    static final String BRIDGE = "com/example/aiprobe/runtime/ProbeRuntime";
    private static final ILog LOG = LogManager.getLogger(RuntimeLineWatch.class);
    private static final RuntimeLineWatch INSTANCE = connect();

    private final Instrumentation instrumentation;
    private final Class<?> bridge;
    private final ThreadLocal<RuntimeException> transformationError = new ThreadLocal<>();
    private volatile Plan transforming = Plan.EMPTY;
    private volatile Plan applied = Plan.EMPTY;

    private RuntimeLineWatch(Instrumentation instrumentation, Class<?> bridge) {
        this.instrumentation = instrumentation;
        this.bridge = bridge;
    }

    static boolean available() {
        return INSTANCE != null;
    }

    static void apply(Map<String, Candidate> candidates) {
        if (INSTANCE != null) {
            INSTANCE.update(candidates);
        }
    }

    private static RuntimeLineWatch connect() {
        try {
            // 通过系统类加载器获取 premain 保存的句柄，避免 SkyWalking 插件加载器创建第二份状态。
            Class<?> bridge = Class.forName(BRIDGE.replace('/', '.'), false, ClassLoader.getSystemClassLoader());
            var instrumentation = (Instrumentation) bridge.getMethod("instrumentation").invoke(null);
            if (instrumentation == null || !instrumentation.isRetransformClassesSupported()) {
                return null;
            }
            var runtime = new RuntimeLineWatch(instrumentation, bridge);
            BiConsumer<String, Object> callback = runtime::observe;
            bridge.getMethod("installObserver", BiConsumer.class).invoke(null, callback);
            instrumentation.addTransformer(runtime, true);
            LOG.info("Runtime line watch retransformation enabled");
            return runtime;
        } catch (ClassNotFoundException ex) {
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            LOG.warn("Could not enable runtime line watch: " + ex);
            return null;
        }
    }

    private synchronized void update(Map<String, Candidate> candidates) {
        Plan previous = applied;
        var byClass = new HashMap<String, List<Probe>>();
        var byKey = new HashMap<String, Probe>();
        var byId = new HashMap<String, Probe>();
        for (Candidate candidate : candidates.values()) {
            Probe installed = previous.byId().get(candidate.id());
            Probe probe = installed != null && candidate.equals(installed.candidate())
                    ? installed : new Probe(candidate);
            byId.put(candidate.id(), probe);
            byKey.put(probe.key(), probe);
            byClass.computeIfAbsent(candidate.className(), ignored -> new ArrayList<>()).add(probe);
        }
        byClass.replaceAll((name, probes) -> List.copyOf(probes));
        Plan next = new Plan(Map.copyOf(byClass), Map.copyOf(byKey), Map.copyOf(byId));
        if (next.byId().equals(previous.byId())) {
            return;
        }

        var changed = new java.util.HashSet<>(previous.byClass().keySet());
        changed.addAll(next.byClass().keySet());
        changed.removeIf(name -> java.util.Objects.equals(previous.byClass().get(name), next.byClass().get(name)));
        var loaded = new ArrayList<Class<?>>();
        for (Class<?> type : instrumentation.getAllLoadedClasses()) {
            if (type.getClassLoader() != null && changed.contains(type.getName())) {
                if (canAccessBridge(type.getModule(), type.getClassLoader()) && instrumentation.isModifiableClass(type)) {
                    loaded.add(type);
                } else {
                    LOG.warn("Runtime line watch cannot instrument class " + type.getName());
                }
            }
        }
        transforming = next;
        boolean retransformed = false;
        try {
            // 一次重转换全部受影响的已加载类。未加载的类会在首次加载时使用新计划。
            if (!loaded.isEmpty()) {
                instrumentation.retransformClasses(loaded.toArray(Class<?>[]::new));
                retransformed = true;
                RuntimeException failure = transformationError.get();
                if (failure != null) {
                    throw failure;
                }
            }
            applied = next;
        } catch (UnmodifiableClassException | RuntimeException | LinkageError ex) {
            transforming = previous;
            if (retransformed) {
                // Transformer 异常不会让 JVM 自动撤销，需恢复之前已经生效的字节码。
                try {
                    instrumentation.retransformClasses(loaded.toArray(Class<?>[]::new));
                } catch (UnmodifiableClassException | RuntimeException | LinkageError rollbackError) {
                    ex.addSuppressed(rollbackError);
                }
            }
            throw new IllegalStateException("Could not retransform classes for runtime line watch", ex);
        } finally {
            transformationError.remove();
        }
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String internalName, Class<?> loaded,
                            ProtectionDomain domain, byte[] bytes) {
        if (loader == null || internalName == null) {
            return null;
        }
        List<Probe> probes = transforming.byClass().get(internalName.replace('/', '.'));
        if (probes == null || !canAccessBridge(module, loader)) {
            return null;
        }
        try {
            return LineWatchInstrumentation.rewriteForRuntime(loader, bytes, probes);
        } catch (RuntimeException | LinkageError ex) {
            LOG.warn("Could not transform runtime watch class " + internalName + ": " + ex);
            if (loaded != null) {
                transformationError.set(new IllegalStateException("Transformer failed for " + internalName, ex));
            }
            return null;
        }
    }

    private boolean canAccessBridge(Module module, ClassLoader loader) {
        if (module != null && !module.canRead(bridge.getModule())) {
            return false;
        }
        try {
            return Class.forName(bridge.getName(), false, loader) == bridge;
        } catch (ClassNotFoundException | LinkageError ex) {
            return false;
        }
    }

    private void observe(String key, Object value) {
        Probe probe = applied.byKey().get(key);
        if (probe != null) {
            LineWatchInstrumentation.record(probe.candidate(), probe.path(), value, probe.fieldWarning());
        }
    }

    record Probe(Candidate candidate, String key, String[] path, AtomicBoolean fieldWarning) {
        Probe(Candidate candidate) {
            this(candidate, UUID.randomUUID().toString(),
                    candidate.expression().isEmpty() ? new String[0] : candidate.expression().split("\\."),
                    new AtomicBoolean());
        }
    }

    private record Plan(Map<String, List<Probe>> byClass, Map<String, Probe> byKey, Map<String, Probe> byId) {
        private static final Plan EMPTY = new Plan(Map.of(), Map.of(), Map.of());
    }
}
