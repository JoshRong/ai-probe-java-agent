package com.example.aiprobe.agent;

import static org.apache.skywalking.apm.dependencies.net.bytebuddy.matcher.ElementMatchers.named;

import com.example.aiprobe.agent.WatchRules.Candidate;

import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.skywalking.apm.agent.core.context.ContextManager;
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
    private static final WatchRules RULES = new WatchRules();
    private static final String BRIDGE = "_$aiProbeLineWatch";
    private static final String CONSUMER = "java/util/function/Consumer";
    private static final String CALLBACK = "L" + CONSUMER + ";";

    @Override
    protected ClassMatch enhanceClass() {
        String[] classes = RULES.startup.values().stream().map(Candidate::className)
                .distinct().toArray(String[]::new);
        return switch (classes.length) {
            case 0 -> NameMatch.byName("<disabled>");
            case 1 -> NameMatch.byName(classes[0]);
            default -> MultiClassNameMatch.byMultiClassMatch(classes);
        };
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
        var visitors = new AsmVisitorWrapper.ForDeclaredMethods().writerFlags(ClassWriter.COMPUTE_FRAMES);
        int index = 0;
        for (Candidate candidate : RULES.startup.values()) {
            if (!candidate.className().equals(type.getName())) {
                continue;
            }
            String[] path = candidate.expression().isEmpty() ? new String[0] : candidate.expression().split("\\.");
            Map<String, Local> matches = findLocals(loader, type.getInternalName(), candidate, path);
            if (matches.isEmpty()) {
                continue;
            }
            // 注入代码通过 JDK 接口调用回调，避免业务类依赖 Agent 类加载器。
            String bridge = BRIDGE + index++;
            var fieldWarning = new AtomicBoolean();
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
                        Local local = matches.get(method.getDescriptor());
                        return local == null ? visitor
                                : inject(owner.getInternalName(), visitor, local, candidate, bridge);
                    });
        }
        return index == 0 ? builder : builder.visit(visitors);
    }

    private static Map<String, Local> findLocals(ClassLoader loader, String owner, Candidate candidate, String[] path) {
        var executableLine = new AtomicBoolean();
        var matches = new java.util.HashMap<String, Local>();
        try (var input = loader.getResourceAsStream(owner + ".class")) {
            if (input == null) {
                LOG.warn("Line watch candidate " + candidate.id() + ": class bytes unavailable");
                return matches;
            }
            new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!candidate.method().equals(method)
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
                            matches.put(descriptor, new Local(slot, parameters[index]));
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
                                matches.put(descriptor, match);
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

    private static MethodVisitor inject(String owner, MethodVisitor visitor, Local local, Candidate candidate,
                                        String bridge) {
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
                super.visitFieldInsn(Opcodes.GETSTATIC, owner, bridge, CALLBACK);
                super.visitVarInsn(local.type.getOpcode(Opcodes.ILOAD), local.index);
                String wrapper = switch (local.type.getSort()) {
                    case Type.BOOLEAN -> "Boolean";
                    case Type.BYTE -> "Byte";
                    case Type.CHAR -> "Character";
                    case Type.SHORT -> "Short";
                    case Type.INT -> "Integer";
                    case Type.FLOAT -> "Float";
                    case Type.LONG -> "Long";
                    case Type.DOUBLE -> "Double";
                    default -> null;
                };
                if (wrapper != null) {
                    String boxed = "java/lang/" + wrapper;
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, boxed, "valueOf",
                            "(" + local.type.getDescriptor() + ")L" + boxed + ";", false);
                }
                super.visitMethodInsn(Opcodes.INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)V", true);
            }
        };
    }

    private static void record(Candidate candidate, String[] path, Object value,
                               AtomicBoolean fieldWarning) {
        try {
            if (!ContextManager.isActive()) {
                return;
            }
            // 每个候选点单独记录首次命中，同一请求可以采集多个候选点。
            var runtime = ContextManager.getRuntimeContext();
            if (runtime.get(candidate) != null) {
                return;
            }
            // 行间表达式的首段是局部变量名，入参表达式则从第一个字段开始。
            for (int index = candidate.atEntry() ? 0 : 1; index < path.length && value != null; index++) {
                var field = value.getClass().getDeclaredField(path[index]);
                if (Modifier.isStatic(field.getModifiers()) || !field.trySetAccessible()) {
                    throw new IllegalAccessException("instance field is not accessible: " + path[index]);
                }
                value = field.get(value);
            }
            boolean scalar = value == null || value instanceof String || value instanceof Boolean
                    || value instanceof Character || value instanceof Byte || value instanceof Short
                    || value instanceof Integer || value instanceof Long || value instanceof Float || value instanceof Double;
            boolean expandObject = candidate.atEntry() && path.length == 0 && !scalar;
            String text = expandObject ? snapshot(value, 3, new int[]{64}).toString()
                    : scalar ? String.valueOf(value) : "<" + value.getClass().getName() + ">";
            int limit = expandObject ? 4096 : 256;
            if (text.length() > limit) {
                text = text.substring(0, limit - 1) + "…";
            }
            ContextManager.activeSpan().log(System.currentTimeMillis(), Map.of("probe.snapshot",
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

    private static JsonElement snapshot(Object value, int depth, int[] remaining) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof String || value instanceof Character || value instanceof Enum<?>) {
            String text = value instanceof Enum<?> constant ? constant.name() : String.valueOf(value);
            return new JsonPrimitive(text.length() > 256 ? text.substring(0, 255) + "…" : text);
        }
        if (value instanceof Boolean bool) {
            return new JsonPrimitive(bool);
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
            var array = new JsonArray();
            for (int index = 0; index < Array.getLength(value) && remaining[0] > 0; index++) {
                remaining[0]--;
                array.add(snapshot(Array.get(value, index), depth - 1, remaining));
            }
            if (array.size() < Array.getLength(value)) {
                array.add("…");
            }
            return array;
        }
        var object = new JsonObject();
        // 只读实例字段，不调用 getter 或对象的 toString()。
        for (Class<?> owner = type; owner != null && owner.getClassLoader() != null; owner = owner.getSuperclass()) {
            for (var field : owner.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic() || object.has(field.getName())) {
                    continue;
                }
                if (remaining[0] == 0) {
                    object.addProperty("…", "字段已截断");
                    return object;
                }
                remaining[0]--;
                try {
                    if (field.trySetAccessible()) {
                        object.add(field.getName(), snapshot(field.get(value), depth - 1, remaining));
                    }
                } catch (IllegalAccessException | RuntimeException ignored) {
                    // 单个字段不可读时，继续采集其余字段。
                }
            }
        }
        return object;
    }

    private record Local(int index, Type type) {
    }
}
