package com.example.aiprobe.agent;

import java.util.List;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.Label;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.MethodVisitor;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.Opcodes;
import org.apache.skywalking.apm.dependencies.net.bytebuddy.jar.asm.Type;

/** 只修改方法体，以支持已加载类的重转换。 */
final class MethodLogVisitor extends MethodVisitor {
    private static final String EXECUTOR = "Ljava/util/concurrent/Executor;";
    private static final String FUTURE = "Ljava/util/concurrent/CompletableFuture;";
    private static final String RUNNABLE = "Ljava/lang/Runnable;";
    private static final String CALLABLE = "Ljava/util/concurrent/Callable;";
    private static final String SUPPLIER = "Ljava/util/function/Supplier;";
    private final String owner;
    private final Type[] arguments;
    private final boolean isStatic;
    private final List<RuntimeLineWatch.Probe> probes;
    private final Label start = new Label();

    MethodLogVisitor(MethodVisitor visitor, String owner, String descriptor, int access,
                     List<RuntimeLineWatch.Probe> probes) {
        super(Opcodes.ASM9, visitor);
        this.owner = owner;
        this.arguments = Type.getArgumentTypes(descriptor);
        this.isStatic = (access & Opcodes.ACC_STATIC) != 0;
        this.probes = probes;
    }

    @Override
    public void visitCode() {
        super.visitCode();
        super.visitLdcInsn(probes.size());
        super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        for (int index = 0; index < probes.size(); index++) {
            super.visitInsn(Opcodes.DUP);
            super.visitLdcInsn(index);
            super.visitLdcInsn(probes.get(index).key());
            super.visitInsn(Opcodes.AASTORE);
        }
        super.visitLdcInsn(arguments.length + 1);
        super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        super.visitInsn(Opcodes.DUP);
        super.visitInsn(Opcodes.ICONST_0);
        super.visitLdcInsn(Type.getObjectType(owner));
        super.visitInsn(Opcodes.AASTORE);
        int slot = isStatic ? 0 : 1;
        for (int index = 0; index < arguments.length; index++) {
            Type type = arguments[index];
            super.visitInsn(Opcodes.DUP);
            super.visitLdcInsn(index + 1);
            super.visitVarInsn(type.getOpcode(Opcodes.ILOAD), slot);
            LineWatchInstrumentation.box(mv, type);
            super.visitInsn(Opcodes.AASTORE);
            slot += type.getSize();
        }
        bridge("enterLogs", "([Ljava/lang/String;[Ljava/lang/Object;)V");
        super.visitLabel(start);
    }

    @Override
    public void visitInsn(int opcode) {
        if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
            bridge("exitLogs", "()V");
        }
        super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
        // 放在原有异常处理器之后，只处理真正离开方法的异常（包括隐式异常）。
        Label end = new Label();
        super.visitTryCatchBlock(start, end, end, null);
        super.visitLabel(end);
        bridge("exitLogs", "()V");
        super.visitInsn(Opcodes.ATHROW);
        super.visitMaxs(maxStack, maxLocals);
    }

    @Override
    public void visitMethodInsn(int opcode, String target, String name, String descriptor, boolean isInterface) {
        if (opcode == Opcodes.INVOKESTATIC && "java/util/concurrent/CompletableFuture".equals(target)) {
            if ("runAsync".equals(name)) {
                wrapFuture(descriptor, RUNNABLE, "wrapRunnable");
            } else if ("supplyAsync".equals(name)) {
                wrapFuture(descriptor, SUPPLIER, "wrapSupplier");
            }
        } else if (opcode == Opcodes.INVOKEINTERFACE || opcode == Opcodes.INVOKEVIRTUAL) {
            switch (target) {
                case "java/util/concurrent/Executor":
                case "java/util/concurrent/ExecutorService":
                case "java/util/concurrent/ScheduledExecutorService":
                case "java/util/concurrent/AbstractExecutorService":
                case "java/util/concurrent/ThreadPoolExecutor":
                case "java/util/concurrent/ScheduledThreadPoolExecutor":
                    if ("execute".equals(name) && ("(" + RUNNABLE + ")V").equals(descriptor)) {
                        wrap(RUNNABLE, "wrapRunnable");
                    } else if ("submit".equals(name)) {
                        if (("(" + RUNNABLE + ")Ljava/util/concurrent/Future;").equals(descriptor)) {
                            wrap(RUNNABLE, "wrapRunnable");
                        } else if (("(" + CALLABLE + ")Ljava/util/concurrent/Future;").equals(descriptor)) {
                            wrap(CALLABLE, "wrapCallable");
                        }
                    }
                    break;
                default:
                    break;
            }
        }
        super.visitMethodInsn(opcode, target, name, descriptor, isInterface);
    }

    private void wrapFuture(String descriptor, String taskType, String wrapper) {
        if (("(" + taskType + ")" + FUTURE).equals(descriptor)) {
            wrap(taskType, wrapper);
        } else if (("(" + taskType + EXECUTOR + ")" + FUTURE).equals(descriptor)) {
            // 两个实参都是单槽引用，交换后包装第一个实参，再恢复调用顺序。
            super.visitInsn(Opcodes.SWAP);
            wrap(taskType, wrapper);
            super.visitInsn(Opcodes.SWAP);
        }
    }

    private void wrap(String type, String name) {
        bridge(name, "(" + type + ")" + type);
    }

    private void bridge(String name, String descriptor) {
        super.visitMethodInsn(Opcodes.INVOKESTATIC, RuntimeLineWatch.BRIDGE, name, descriptor, false);
    }
}
