package com.example.aiprobe.agent;

import static org.apache.skywalking.apm.dependencies.net.bytebuddy.matcher.ElementMatchers.named;

import com.example.aiprobe.agent.WatchRules.Candidate;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.skywalking.apm.agent.core.context.ContextManager;
import org.apache.skywalking.apm.agent.core.context.RuntimeContext;
import org.apache.skywalking.apm.agent.core.logging.api.ILog;
import org.apache.skywalking.apm.agent.core.logging.api.LogManager;
import org.apache.skywalking.apm.agent.core.plugin.EnhanceContext;
import org.apache.skywalking.apm.agent.core.plugin.interceptor.ConstructorInterceptPoint;
import org.apache.skywalking.apm.agent.core.plugin.interceptor.InstanceMethodsInterceptPoint;
import org.apache.skywalking.apm.agent.core.plugin.interceptor.enhance.ClassInstanceMethodsEnhancePluginDefine;
import org.apache.skywalking.apm.agent.core.plugin.match.ClassMatch;
import org.apache.skywalking.apm.agent.core.plugin.match.MultiClassNameMatch;
import org.apache.skywalking.apm.agent.core.plugin.match.NameMatch;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.asm.AsmVisitorWrapper;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.description.modifier.FieldManifestation;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.description.modifier.Ownership;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.description.modifier.SyntheticState;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.description.modifier.Visibility;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.description.type.TypeDescription;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.dynamic.DynamicType;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.implementation.LoadedTypeInitializer;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.ClassReader;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.ClassVisitor;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.ClassWriter;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.Label;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.MethodVisitor;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.Opcodes;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.Type;
import org.apache.skywalking.apm.dependencies.com.google.gson.JsonArray;
import org.apache.skywalking.apm.dependencies.com.google.gson.JsonElement;
import org.apache.skywalking.apm.dependencies.com.google.gson.JsonNull;
import org.apache.skywalking.apm.dependencies.com.google.gson.JsonObject;
import org.apache.skywalking.apm.dependencies.com.google.gson.JsonPrimitive;

public class LineWatchInstrumentation extends ClassInstanceMethodsEnhancePluginDefine {
    private static final ILog LOG = LogManager.getLogger(LineWatchInstrumentation.class);
    // 插件加载早于 ServiceManager.boot，必须在规则订阅和原生上报创建通道前完成。
    static {
        AgentNettyCompatibility.initialize();
    }

    private static final WatchRules RULES = new WatchRules();
    private static final String BRIDGE = "_$aiProbeLineWatch";
    private static final String CONSUMER = "java/util/function/Consumer";
    private static final String CALLBACK = "L" + CONSUMER + ";";

    @Override
    protected ClassMatch enhanceClass() {
        if (RuntimeLineWatch.available()) {
            RULES.installRuntime();
            return NameMatch.byName("<disabled>");
        }
        if (RULES.activeSnapshot().values().stream().anyMatch(candidate -> candidate.logWatch() != null)) {
            LOG.warn("Method log watch requires runtime retransformation");
        }
        String[] classes = RULES.startup.values().stream().filter(candidate -> candidate.logWatch() == null)
                .map(Candidate::className)
                .distinct().toArray(String[]::new);
        if (classes.length == 0) {
            return NameMatch.byName("<disabled>");
        }
        if (classes.length == 1) {
            return NameMatch.byName(classes[0]);
        }
        return MultiClassNameMatch.byMultiClassMatch(classes);
    }

    @Override
    public ConstructorInterceptPoint[] getConstructorsInterceptPoints() {
        return null;
    }

    @Override
    public InstanceMethodsInterceptPoint[] getInstanceMethodsInterceptPoints() {
        return null;
    }

    @Override
    protected DynamicType.Builder<?> enhanceInstance(TypeDescription type, DynamicType.Builder<?> builder,
                                                      ClassLoader loader, EnhanceContext context) {
        if (loader == null) {
            return builder;
        }
        AsmVisitorWrapper.ForDeclaredMethods visitors = new AsmVisitorWrapper.ForDeclaredMethods().writerFlags(ClassWriter.COMPUTE_FRAMES);
        int index = 0;
        for (Candidate candidate : RULES.startup.values()) {
            if (candidate.logWatch() != null || !candidate.className().equals(type.getName())) {
                continue;
            }
            String[] path = candidate.expression().isEmpty() ? new String[0] : candidate.expression().split("\\.");
            Map<String, Local> matches = findLocals(loader, type.getInternalName(), candidate, path, null);
            if (matches.isEmpty()) {
                continue;
            }
            // 注入代码通过 JDK 接口调用回调，避免业务类依赖 Agent 类加载器。
            String bridge = BRIDGE + index++;
            AtomicBoolean fieldWarning = new AtomicBoolean();
            Consumer<Object> observer = value -> {
                if (RULES.isActive(candidate)) {
                    record(candidate, path, value, fieldWarning);
                }
            };
            builder = builder.defineField(bridge, Consumer.class, Visibility.PRIVATE, Ownership.STATIC,
                            SyntheticState.SYNTHETIC, FieldManifestation.VOLATILE)
                    .initializer(new LoadedTypeInitializer.ForStaticField(bridge, observer));
            visitors = visitors.method(named(candidate.method()),
                    (owner, method, visitor, implementation, pool, writer, reader) -> {
                        Local local = matches.get(method.getInternalName() + method.getDescriptor());
                        return local == null ? visitor
                                : inject(owner.getInternalName(), visitor, local, candidate, bridge, null);
                    });
        }
        return index == 0 ? builder : builder.visit(visitors);
    }

    private static Map<String, Local> findLocals(ClassLoader loader, String owner, Candidate candidate, String[] path, ClassReader incoming) {
        AtomicBoolean executableLine = new AtomicBoolean();
        Map<String, Local> matches = new java.util.HashMap<String, Local>();
        try (InputStream input = incoming == null ? loader.getResourceAsStream(owner + ".class") : null) {
            if (incoming == null && input == null) {
                LOG.warn("Line watch candidate " + candidate.id() + ": class bytes unavailable");
                return matches;
            }
            ClassReader reader = incoming == null ? new ClassReader(input) : incoming;
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String descriptor,
                                                 String signature, String[] exceptions) {
                    // 行号通常保留在其他 Agent 重定基后的原始方法上，入口探针则留在被调用的方法上。
                    boolean sameMethod = candidate.method().equals(method)
                            || incoming != null && !candidate.atEntry()
                            && method.startsWith(candidate.method() + "$original$");
                    if (!sameMethod
                            || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                        return null;
                    }
                    if (candidate.atEntry()) {
                        Type[] parameters = Type.getArgumentTypes(descriptor);
                        int index = candidate.argumentIndex();
                        if (index < parameters.length) {
                            // 实例方法的第一个槽位是 this，long 和 double 各占两个槽位。
                            int slot = (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
                            for (int parameter = 0; parameter < index; parameter++) {
                                slot += parameters[parameter].getSize();
                            }
                            matches.put(method + descriptor, new Local(slot, parameters[index]));
                        }
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        private final Map<Label, Integer> labels = new IdentityHashMap<>();
                        private final ArrayList<Label> locations = new ArrayList<>();
                        private Local match;

                        @Override
                        public void visitLabel(Label label) {
                            labels.put(label, labels.size());
                        }

                        @Override
                        public void visitLineNumber(int line, Label start) {
                            if (line == candidate.line()) {
                                executableLine.set(true);
                                locations.add(start);
                            }
                        }

                        @Override
                        public void visitLocalVariable(String variable, String desc, String sig,
                                                       Label start, Label end, int index) {
                            if (path[0].equals(variable) && locations.size() == 1) {
                                int position = labels.get(locations.get(0));
                                if (position >= labels.get(start) && position < labels.get(end)) {
                                    match = new Local(index, Type.getType(desc));
                                }
                            }
                        }

                        @Override
                        public void visitEnd() {
                            if (match != null) {
                                matches.put(method + descriptor, match);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_FRAMES);
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Line watch candidate " + candidate.id() + ": unable to read debug information: " + ex);
            matches.clear();
            return matches;
        }
        if (matches.isEmpty() && candidate.atEntry()) {
            LOG.warn("Line watch candidate " + candidate.id() + ": no executable method "
                    + candidate.method() + " with argument index " + candidate.argumentIndex());
        } else if (matches.isEmpty()) {
            LOG.warn("Line watch candidate " + candidate.id() + (executableLine.get()
                    ? ": local variable is not visible at a unique location on line " + candidate.line()
                    : ": no executable location for " + candidate.method() + ":" + candidate.line()));
        }
        return matches;
    }

    static byte[] rewriteForRuntime(ClassLoader loader, byte[] bytes, java.util.List<RuntimeLineWatch.Probe> probes) {
        ClassReader reader = new ClassReader(bytes);
        Map<RuntimeLineWatch.Probe, Map<String, Local>> matches = new java.util.LinkedHashMap<RuntimeLineWatch.Probe, Map<String, Local>>();
        List<RuntimeLineWatch.Probe> logProbes = new ArrayList<>();
        for (RuntimeLineWatch.Probe probe : probes) {
            if (probe.candidate().logWatch() != null) {
                logProbes.add(probe);
                continue;
            }
            Map<String, Local> locations = findLocals(loader, reader.getClassName(), probe.candidate(), probe.path(), reader);
            if (!locations.isEmpty()) {
                matches.put(probe, locations);
            }
        }
        if (matches.isEmpty() && logProbes.isEmpty()) {
            return null;
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected ClassLoader getClassLoader() {
                return loader;
            }
        };
        List<RuntimeLineWatch.Probe> unmatched = new ArrayList<>(logProbes);
        // 重转换只改方法体，业务类的字段和方法签名保持原样。
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String method, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, method, descriptor, signature, exceptions);
                for (Map.Entry<RuntimeLineWatch.Probe, Map<String, Local>> entry : matches.entrySet()) {
                    Local local = entry.getValue().get(method + descriptor);
                    if (local != null) {
                        RuntimeLineWatch.Probe probe = entry.getKey();
                        visitor = inject(reader.getClassName(), visitor, local, probe.candidate(), null, probe.key());
                    }
                }
                if (!logProbes.isEmpty() && (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE
                        | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0) {
                    List<RuntimeLineWatch.Probe> selected = new ArrayList<>();
                    for (RuntimeLineWatch.Probe probe : logProbes) {
                        Candidate candidate = probe.candidate();
                        if (method.equals(candidate.method()) && candidate.logWatch().matches(descriptor)) {
                            selected.add(probe);
                            unmatched.remove(probe);
                        }
                    }
                    if (!selected.isEmpty()) {
                        visitor = new MethodLogVisitor(visitor, reader.getClassName(), descriptor, access, selected);
                    }
                }
                return visitor;
            }
        }, ClassReader.SKIP_FRAMES);
        for (RuntimeLineWatch.Probe probe : unmatched) {
            LOG.warn("Method log watch " + probe.candidate().id() + ": target method has no matching body");
        }
        return matches.isEmpty() && unmatched.size() == logProbes.size() ? null : writer.toByteArray();
    }

    private static MethodVisitor inject(String owner, MethodVisitor visitor, Local local, Candidate candidate,
                                        String bridge, String runtimeKey) {
        return new MethodVisitor(Opcodes.ASM9, visitor) {
            @Override
            public void visitCode() {
                super.visitCode();
                if (candidate.atEntry()) {
                    emitObservation();
                }
            }

            @Override
            public void visitLineNumber(int line, Label start) {
                super.visitLineNumber(line, start);
                if (!candidate.atEntry() && line == candidate.line()) {
                    emitObservation();
                }
            }

            private void emitObservation() {
                if (runtimeKey == null) {
                    super.visitFieldInsn(Opcodes.GETSTATIC, owner, bridge, CALLBACK);
                } else {
                    super.visitLdcInsn(runtimeKey);
                }
                super.visitVarInsn(local.type.getOpcode(Opcodes.ILOAD), local.index);
                box(mv, local.type);
                if (runtimeKey == null) {
                    super.visitMethodInsn(Opcodes.INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)V", true);
                } else {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, RuntimeLineWatch.BRIDGE, "emit",
                            "(Ljava/lang/String;Ljava/lang/Object;)V", false);
                }
            }
        };
    }

    static void box(MethodVisitor visitor, Type type) {
        String wrapper;
        switch (type.getSort()) {
            case Type.BOOLEAN:
                wrapper = "Boolean";
                break;
            case Type.BYTE:
                wrapper = "Byte";
                break;
            case Type.CHAR:
                wrapper = "Character";
                break;
            case Type.SHORT:
                wrapper = "Short";
                break;
            case Type.INT:
                wrapper = "Integer";
                break;
            case Type.FLOAT:
                wrapper = "Float";
                break;
            case Type.LONG:
                wrapper = "Long";
                break;
            case Type.DOUBLE:
                wrapper = "Double";
                break;
            default:
                wrapper = null;
                break;
        }
        if (wrapper != null) {
            String boxed = "java/lang/" + wrapper;
            visitor.visitMethodInsn(Opcodes.INVOKESTATIC, boxed, "valueOf",
                    "(" + type.getDescriptor() + ")L" + boxed + ";", false);
        }
    }

    static void record(Candidate candidate, String[] path, Object value,
                               AtomicBoolean fieldWarning) {
        try {
            if (!ContextManager.isActive()) {
                return;
            }
            // 每个候选点单独记录首次命中，同一请求可以采集多个候选点。
            RuntimeContext runtime = ContextManager.getRuntimeContext();
            if (runtime.get(candidate) != null) {
                return;
            }
            // 行间表达式的首段是局部变量名，入参表达式则从第一个字段开始。
            for (int index = candidate.atEntry() ? 0 : 1; index < path.length && value != null; index++) {
                Field field = value.getClass().getDeclaredField(path[index]);
                if (Modifier.isStatic(field.getModifiers()) || !makeAccessible(field)) {
                    throw new IllegalAccessException("instance field is not accessible: " + path[index]);
                }
                value = field.get(value);
            }
            boolean scalar = value == null || value instanceof String || value instanceof Boolean
                    || value instanceof Character || value instanceof Byte || value instanceof Short
                    || value instanceof Integer || value instanceof Long || value instanceof Float || value instanceof Double;
            // 行间观察和完整入参共用对象快照格式，指定入参字段时沿用原来的值格式。
            boolean expandObject = !scalar && (!candidate.atEntry() || path.length == 0);
            String text = expandObject ? snapshot(value, 3, new int[]{64}).toString()
                    : scalar ? String.valueOf(value) : "<" + value.getClass().getName() + ">";
            int limit = expandObject ? 4096 : 256;
            if (text.length() > limit) {
                text = text.substring(0, limit - 1) + "…";
            }
            ContextManager.activeSpan().log(System.currentTimeMillis(), Collections.singletonMap("probe.snapshot",
                    candidate.className() + "." + candidate.method() + ":"
                            + (candidate.atEntry() ? "entry" : candidate.line())
                            + "\n" + candidate.valueLabel() + " = " + text));
            runtime.put(candidate, Boolean.TRUE);
        } catch (ReflectiveOperationException ex) {
            if (fieldWarning.compareAndSet(false, true)) {
                LOG.warn("Line watch candidate " + candidate.id() + ": " + ex);
            }
        } catch (RuntimeException ignored) {
            // 采集失败时继续执行业务方法。
        }
    }

    private static boolean makeAccessible(Field field) {
        try {
            field.setAccessible(true);
            return true;
        } catch (RuntimeException ex) {
            // 安全管理器或模块限制拒绝访问时，沿用字段不可读的处理。
            return false;
        }
    }

    private static JsonElement snapshot(Object value, int depth, int[] remaining) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof String || value instanceof Character || value instanceof Enum<?>) {
            String text = value instanceof Enum<?> ? ((Enum<?>) value).name() : String.valueOf(value);
            return new JsonPrimitive(text.length() > 256 ? text.substring(0, 255) + "…" : text);
        }
        if (value instanceof Boolean) {
            return new JsonPrimitive((Boolean) value);
        }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return new JsonPrimitive((Number) value);
        }
        if (value instanceof Double || value instanceof Float) {
            Number number = (Number) value;
            return Double.isFinite(number.doubleValue()) ? new JsonPrimitive(number)
                    : new JsonPrimitive(number.toString());
        }
        Class<?> type = value.getClass();
        // 限制递归深度和字段总数，循环引用也会在深度上限处停止。
        if (depth == 0 || type.getClassLoader() == null && !type.isArray()) {
            return new JsonPrimitive("<" + type.getName() + ">");
        }
        if (type.isArray()) {
            JsonArray array = new JsonArray();
            for (int index = 0; index < Array.getLength(value) && remaining[0] > 0; index++) {
                remaining[0]--;
                array.add(snapshot(Array.get(value, index), depth - 1, remaining));
            }
            if (array.size() < Array.getLength(value)) {
                array.add("…");
            }
            return array;
        }
        JsonObject object = new JsonObject();
        // 只读实例字段，不调用 getter 或对象的 toString()。
        for (Class<?> owner = type; owner != null && owner.getClassLoader() != null; owner = owner.getSuperclass()) {
            for (Field field : owner.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic() || object.has(field.getName())) {
                    continue;
                }
                if (remaining[0] == 0) {
                    object.addProperty("…", "字段已截断");
                    return object;
                }
                remaining[0]--;
                try {
                    if (makeAccessible(field)) {
                        object.add(field.getName(), snapshot(field.get(value), depth - 1, remaining));
                    }
                } catch (IllegalAccessException | RuntimeException ignored) {
                    // 单个字段不可读时，继续采集其余字段。
                }
            }
        }
        return object;
    }

    private static final class Local {
        private final int index;
        private final Type type;

        Local(int index, Type type) {
            this.index = index;
            this.type = type;
        }
    }
}
