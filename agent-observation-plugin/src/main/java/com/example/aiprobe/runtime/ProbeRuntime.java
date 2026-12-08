package com.example.aiprobe.runtime;

import java.lang.instrument.Instrumentation;
import java.util.concurrent.Callable;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** 提供 JVM 重转换能力和业务字节码可访问的无状态入口。 */
public final class ProbeRuntime {
    private static volatile Instrumentation instrumentation;
    private static volatile BiConsumer<String, Object> observer;

    private static volatile BiFunction<String[], Object[], Supplier<Runnable>> logObserver;
    private static final ThreadLocal<Scope> SCOPES = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> EVALUATING = new ThreadLocal<>();

    public static void installLogObserver(BiFunction<String[], Object[], Supplier<Runnable>> callback) {
        logObserver = callback;
    }

    public static void enterLogs(String[] keys, Object[] input) {
        Supplier<Runnable> activation = null;
        BiFunction<String[], Object[], Supplier<Runnable>> callback = logObserver;
        if (callback != null && EVALUATING.get() == null) {
            EVALUATING.set(Boolean.TRUE);
            try {
                activation = callback.apply(keys, input);
            } catch (RuntimeException | LinkageError ignored) {
                // 条件或日志框架故障不能打断业务调用。
            } finally {
                EVALUATING.remove();
            }
        }
        push(activation);
    }

    public static void exitLogs() {
        Scope scope = SCOPES.get();
        if (scope == null) {
            return;
        }
        try {
            if (scope.restore != null) {
                scope.restore.run();
            }
        } finally {
            if (scope.parent == null) {
                SCOPES.remove();
            } else {
                SCOPES.set(scope.parent);
            }
        }
    }

    // 提交线程只捕获观测 ID，执行线程负责恢复自己的 MDC。
    public static Runnable wrapRunnable(Runnable task) {
        Supplier<Runnable> activation = currentActivation();
        if (task == null || activation == null) {
            return task;
        }
        return () -> {
            push(activation);
            try {
                task.run();
            } finally {
                exitLogs();
            }
        };
    }

    public static <T> Callable<T> wrapCallable(Callable<T> task) {
        Supplier<Runnable> activation = currentActivation();
        if (task == null || activation == null) {
            return task;
        }
        return () -> {
            push(activation);
            try {
                return task.call();
            } finally {
                exitLogs();
            }
        };
    }

    public static <T> Supplier<T> wrapSupplier(Supplier<T> task) {
        Supplier<Runnable> activation = currentActivation();
        if (task == null || activation == null) {
            return task;
        }
        return () -> {
            push(activation);
            try {
                return task.get();
            } finally {
                exitLogs();
            }
        };
    }

    private static Supplier<Runnable> currentActivation() {
        Scope scope = SCOPES.get();
        return scope == null ? null : scope.activation;
    }

    private static void push(Supplier<Runnable> activation) {
        Scope parent = SCOPES.get();
        Runnable restore = activation == null ? null : activation.get();
        SCOPES.set(new Scope(parent, restore == null && parent != null ? parent.activation : activation, restore));
    }

    private static final class Scope {
        final Scope parent;
        final Supplier<Runnable> activation;
        final Runnable restore;

        Scope(Scope parent, Supplier<Runnable> activation, Runnable restore) {
            this.parent = parent;
            this.activation = activation;
            this.restore = restore;
        }
    }

    private ProbeRuntime() {
    }

    public static void premain(String arguments, Instrumentation runtime) {
        instrumentation = runtime;
    }

    public static Instrumentation instrumentation() {
        return instrumentation;
    }

    public static void installObserver(BiConsumer<String, Object> callback) {
        observer = callback;
    }

    public static void emit(String key, Object value) {
        BiConsumer<String, Object> callback = observer;
        if (callback != null) {
            try {
                callback.accept(key, value);
            } catch (RuntimeException | LinkageError ignored) {
                // 采集故障不能改变业务方法行为。
            }
        }
    }
}
