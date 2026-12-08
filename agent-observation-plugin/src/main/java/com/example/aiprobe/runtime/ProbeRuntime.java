package com.example.aiprobe.runtime;

import java.lang.instrument.Instrumentation;
import java.util.function.BiConsumer;

/** 提供 JVM 重转换能力和业务字节码可访问的无状态入口。 */
public final class ProbeRuntime {
    private static volatile Instrumentation instrumentation;
    private static volatile BiConsumer<String, Object> observer;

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
