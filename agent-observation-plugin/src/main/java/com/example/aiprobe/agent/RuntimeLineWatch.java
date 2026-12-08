package com.example.aiprobe.agent;

import com.example.aiprobe.agent.WatchRules.Candidate;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.apache.skywalking.apm.agent.core.logging.api.ILog;
import org.apache.skywalking.apm.agent.core.logging.api.LogManager;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.utility.JavaModule;

final class RuntimeLineWatch {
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
            Instrumentation instrumentation = (Instrumentation) bridge.getMethod("instrumentation").invoke(null);
            if (instrumentation == null || !instrumentation.isRetransformClassesSupported()) {
                return null;
            }
            RuntimeLineWatch runtime = new RuntimeLineWatch(instrumentation, bridge);
            BiConsumer<String, Object> callback = runtime::observe;
            bridge.getMethod("installObserver", BiConsumer.class).invoke(null, callback);
            BiFunction<String[], Object[], Supplier<Runnable>> logCallback = runtime::openLogs;
            bridge.getMethod("installLogObserver", BiFunction.class).invoke(null, logCallback);
            instrumentation.addTransformer(runtime.createTransformer(), true);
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
        Map<String, List<Probe>> byClass = new HashMap<String, List<Probe>>();
        Map<String, Probe> byKey = new HashMap<String, Probe>();
        Map<String, Probe> byId = new HashMap<String, Probe>();
        for (Candidate candidate : candidates.values()) {
            Probe installed = previous.byId().get(candidate.id());
            Probe probe = installed != null && candidate.equals(installed.candidate())
                    ? installed : new Probe(candidate);
            byId.put(candidate.id(), probe);
            byKey.put(probe.key(), probe);
            byClass.computeIfAbsent(candidate.className(), ignored -> new ArrayList<>()).add(probe);
        }
        byClass.replaceAll((name, probes) -> {
            probes.sort(java.util.Comparator.comparing(probe -> probe.candidate().id()));
            return Collections.unmodifiableList(probes);
        });
        Plan next = new Plan(Collections.unmodifiableMap(byClass), Collections.unmodifiableMap(byKey), Collections.unmodifiableMap(byId));
        if (next.byId().equals(previous.byId())) {
            return;
        }

        Set<String> changed = new HashSet<>(previous.byClass().keySet());
        changed.addAll(next.byClass().keySet());
        changed.removeIf(name -> java.util.Objects.equals(previous.byClass().get(name), next.byClass().get(name)));
        List<Class<?>> loaded = new ArrayList<Class<?>>();
        for (Class<?> type : instrumentation.getAllLoadedClasses()) {
            if (type.getClassLoader() != null && changed.contains(type.getName())) {
                if (canAccessBridge(JavaModule.ofType(type), type.getClassLoader()) && instrumentation.isModifiableClass(type)) {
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
                instrumentation.retransformClasses(loaded.toArray(new Class<?>[0]));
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
                    instrumentation.retransformClasses(loaded.toArray(new Class<?>[0]));
                } catch (UnmodifiableClassException | RuntimeException | LinkageError rollbackError) {
                    ex.addSuppressed(rollbackError);
                }
            }
            throw new IllegalStateException("Could not retransform classes for runtime line watch", ex);
        } finally {
            transformationError.remove();
        }
    }

    private ClassFileTransformer createTransformer() {
        // 兼容两个回调签名，同时保留 Java 9 及以上 JVM 的模块检查。
        return (ClassFileTransformer) Proxy.newProxyInstance(ClassFileTransformer.class.getClassLoader(),
                new Class<?>[]{ClassFileTransformer.class}, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        switch (method.getName()) {
                            case "equals":
                                return proxy == args[0];
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            default:
                                return RuntimeLineWatch.class.getName();
                        }
                    }
                    int offset = args.length - 5;
                    JavaModule module = offset == 0 || args[0] == null ? null : JavaModule.of(args[0]);
                    return transform(module, (ClassLoader) args[offset], (String) args[offset + 1],
                            (Class<?>) args[offset + 2], (byte[]) args[offset + 4]);
                });
    }

    private byte[] transform(JavaModule module, ClassLoader loader, String internalName, Class<?> loaded,
                             byte[] bytes) {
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

    private boolean canAccessBridge(JavaModule module, ClassLoader loader) {
        if (JavaModule.isSupported() && module != null && !module.canRead(JavaModule.ofType(bridge))) {
            return false;
        }
        try {
            return Class.forName(bridge.getName(), false, loader) == bridge;
        } catch (ClassNotFoundException | LinkageError ex) {
            return false;
        }
    }

    private Supplier<Runnable> openLogs(String[] keys, Object[] input) {
        Plan current = applied;
        Class<?> owner = (Class<?>) input[0];
        Object[] args = java.util.Arrays.copyOfRange(input, 1, input.length);
        for (String key : keys) {
            Probe probe = current.byKey().get(key);
            if (probe != null) {
                Candidate candidate = probe.candidate();
                Supplier<Runnable> scope = candidate.logWatch().scope(candidate.id(), owner, args);
                if (scope != null) {
                    return scope;
                }
            }
        }
        return null;
    }

    private void observe(String key, Object value) {
        Probe probe = applied.byKey().get(key);
        if (probe != null) {
            LineWatchInstrumentation.record(probe.candidate(), probe.path(), value, probe.fieldWarning());
        }
    }

    static final class Probe {
        private final Candidate candidate;
        private final String key;
        private final String[] path;
        private final AtomicBoolean fieldWarning;

        Probe(Candidate candidate, String key, String[] path, AtomicBoolean fieldWarning) {
            this.candidate = candidate;
            this.key = key;
            this.path = path;
            this.fieldWarning = fieldWarning;
        }

        Candidate candidate() {
            return candidate;
        }

        String key() {
            return key;
        }

        String[] path() {
            return path;
        }

        AtomicBoolean fieldWarning() {
            return fieldWarning;
        }
        Probe(Candidate candidate) {
            this(candidate, UUID.randomUUID().toString(),
                    candidate.expression().isEmpty() ? new String[0] : candidate.expression().split("\\."),
                    new AtomicBoolean());
        }
    }

    private static final class Plan {
        private final Map<String, List<Probe>> byClass;
        private final Map<String, Probe> byKey;
        private final Map<String, Probe> byId;

        Plan(Map<String, List<Probe>> byClass, Map<String, Probe> byKey, Map<String, Probe> byId) {
            this.byClass = byClass;
            this.byKey = byKey;
            this.byId = byId;
        }

        Map<String, List<Probe>> byClass() {
            return byClass;
        }

        Map<String, Probe> byKey() {
            return byKey;
        }

        Map<String, Probe> byId() {
            return byId;
        }

        private static final Plan EMPTY = new Plan(Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
    }
}
