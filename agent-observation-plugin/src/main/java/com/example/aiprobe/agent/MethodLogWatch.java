package com.example.aiprobe.agent;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.skywalking.apm.agent.core.logging.api.ILog;
import org.apache.skywalking.apm.agent.core.logging.api.LogManager;

final class MethodLogWatch {
    private static final String FIELD_DESCRIPTOR = "\\[*(?:[ZBCSIJFD]|L[^.;\\[()]+;)";
    private static final Pattern METHOD_DESCRIPTOR =
            Pattern.compile("\\((?:" + FIELD_DESCRIPTOR + ")*\\)(?:V|" + FIELD_DESCRIPTOR + ")");
    private static final ILog LOG = LogManager.getLogger(MethodLogWatch.class);
    private static final ClassValue<Mdc> MDC = new ClassValue<Mdc>() {
        @Override
        protected Mdc computeValue(Class<?> owner) {
            try {
                Class<?> type = Class.forName("org.slf4j.MDC", false, owner.getClassLoader());
                return new Mdc(type.getMethod("get", String.class),
                        type.getMethod("put", String.class, String.class), type.getMethod("remove", String.class));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                // JUL 应用可以直接通过探针上下文关联日志，无需 MDC。
                return null;
            }
        }
    };

    private final String source;
    private final String descriptor;
    private final Map<String, LogFunction> functions;
    private final LogCondition.Expression condition;
    private final AtomicBoolean warned = new AtomicBoolean();

    MethodLogWatch(String source, String descriptor, Map<String, LogFunction> functions) {
        if (descriptor != null && (descriptor.length() > 1024 || !METHOD_DESCRIPTOR.matcher(descriptor).matches())) {
            throw new IllegalArgumentException("invalid JVM method descriptor");
        }
        this.source = source;
        this.descriptor = descriptor;
        this.functions = functions;
        this.condition = source == null ? null : LogCondition.parse(source, functions);
    }

    boolean matches(String methodDescriptor) {
        return descriptor == null || descriptor.equals(methodDescriptor);
    }

    Supplier<Runnable> scope(String ruleId, Class<?> owner, Object[] args) {
        try {
            if (condition != null && !LogCondition.bool(condition.read(owner, args))) {
                return null;
            }
            Mdc mdc = MDC.get(owner);
            String watchId = UUID.randomUUID().toString();
            return () -> {
                Runnable restoreMdc = mdc == null ? null : mdc.open(watchId, ruleId);
                Runnable restoreForwarder = WatchLogForwarder.open(owner, watchId, ruleId);
                return () -> {
                    try {
                        if (restoreMdc != null) restoreMdc.run();
                    } finally {
                        restoreForwarder.run();
                    }
                };
            };
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            if (warned.compareAndSet(false, true)) {
                LOG.warn("Method log watch " + ruleId + " skipped: " + ex.getClass().getSimpleName());
            }
            return null;
        }
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof MethodLogWatch)) {
            return false;
        }
        MethodLogWatch watch = (MethodLogWatch) other;
        return Objects.equals(source, watch.source) && Objects.equals(descriptor, watch.descriptor)
                && functions.equals(watch.functions);
    }

    @Override
    public int hashCode() {
        return Objects.hash(source, descriptor, functions);
    }

    private static final class Mdc {
        private final Method get;
        private final Method put;
        private final Method remove;

        Mdc(Method get, Method put, Method remove) {
            this.get = get;
            this.put = put;
            this.remove = remove;
        }

        Runnable open(String watchId, String ruleId) {
            try {
                String previousId = (String) get.invoke(null, "watchId");
                String previousRule = (String) get.invoke(null, "watchRuleId");
                Runnable restore = () -> {
                    write("watchId", previousId);
                    write("watchRuleId", previousRule);
                };
                if (!write("watchId", watchId) || !write("watchRuleId", ruleId)) {
                    restore.run();
                    return null;
                }
                return restore;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                return null;
            }
        }

        private boolean write(String key, String value) {
            try {
                if (value == null) {
                    remove.invoke(null, key);
                } else {
                    put.invoke(null, key, value);
                }
                return true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                return false;
            }
        }
    }
}
