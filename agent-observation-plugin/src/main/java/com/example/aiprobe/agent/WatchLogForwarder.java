package com.example.aiprobe.agent;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.apache.skywalking.apm.agent.core.boot.ServiceManager;
import org.apache.skywalking.apm.agent.core.conf.Config;
import org.apache.skywalking.apm.agent.core.context.ContextManager;
import org.apache.skywalking.apm.agent.core.logging.api.ILog;
import org.apache.skywalking.apm.agent.core.logging.api.LogManager;
import org.apache.skywalking.apm.agent.core.remote.LogReportServiceClient;
import org.apache.skywalking.apm.network.common.v3.KeyStringValuePair;
import org.apache.skywalking.apm.network.logging.v3.LogData;
import org.apache.skywalking.apm.network.logging.v3.LogDataBody;
import org.apache.skywalking.apm.network.logging.v3.LogTags;
import org.apache.skywalking.apm.network.logging.v3.TextLog;
import org.apache.skywalking.apm.network.logging.v3.TraceContext;

final class WatchLogForwarder {
    private static final ILog LOG = LogManager.getLogger(WatchLogForwarder.class);
    private static final String APPENDER_NAME = "AI_PROBE_METHOD_LOGS";
    private static final int MAX_TEXT = 8192;
    private static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("ai.probe.watch.forwardLogs", "true"));
    private static final Runnable NOOP = () -> { };
    private static final ThreadLocal<Watch> CURRENT = new ThreadLocal<>();
    private static final AtomicBoolean REPORT_WARNING = new AtomicBoolean();
    private static final Handler JUL = new JulCapture();

    private static final ClassValue<LogbackCapture> LOGBACK = new ClassValue<LogbackCapture>() {
        @Override
        protected LogbackCapture computeValue(Class<?> owner) {
            try {
                return new LogbackCapture(owner.getClassLoader());
            } catch (ClassNotFoundException ex) {
                // JUL-only 应用可以没有 SLF4J 和 Logback。
                return null;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                LOG.warn("Could not initialize Logback method log forwarding: " + ex.getClass().getSimpleName());
                return null;
            }
        }
    };

    private WatchLogForwarder() {
    }

    static Runnable open(Class<?> owner, String watchId, String ruleId) {
        if (!ENABLED) {
            return NOOP;
        }
        try {
            LogbackCapture logback = LOGBACK.get(owner);
            if (logback != null) {
                logback.install();
            }
            installJul();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            warn(ex);
        }
        Watch previous = CURRENT.get();
        CURRENT.set(new Watch(watchId, ruleId));
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    private static void installJul() {
        Logger root = Logger.getLogger("");
        synchronized (root) {
            for (Handler handler : root.getHandlers()) {
                if (handler == JUL || "org.slf4j.bridge.SLF4JBridgeHandler".equals(handler.getClass().getName())) {
                    return;
                }
            }
            root.addHandler(JUL);
        }
    }

    private static void report(Watch watch, long timestamp, String text) {
        LogReportServiceClient client = ServiceManager.INSTANCE.findService(LogReportServiceClient.class);
        if (client == null) {
            throw new IllegalStateException("SkyWalking log reporter is unavailable");
        }
        String body = text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT - 1) + "…" : text;
        LogData.Builder log = LogData.newBuilder().setTimestamp(timestamp)
                .setService(Config.Agent.SERVICE_NAME).setServiceInstance(Config.Agent.INSTANCE_NAME)
                .setTags(LogTags.newBuilder().addData(tag("watchId", watch.id))
                        .addData(tag("watchRuleId", watch.ruleId)))
                .setBody(LogDataBody.newBuilder().setType("TEXT").setText(TextLog.newBuilder().setText(body)));
        if (ContextManager.isActive()) {
            log.setTraceContext(TraceContext.newBuilder().setTraceId(ContextManager.getGlobalTraceId())
                    .setTraceSegmentId(ContextManager.getSegmentId()).setSpanId(ContextManager.getSpanId()));
        }
        // 使用 SkyWalking 自带的有限异步队列，业务线程不等待网络。
        client.produce(log);
    }

    private static KeyStringValuePair tag(String key, String value) {
        return KeyStringValuePair.newBuilder().setKey(key).setValue(value).build();
    }

    private static void warn(Throwable error) {
        if (REPORT_WARNING.compareAndSet(false, true)) {
            LOG.warn("Could not forward method log: " + error.getClass().getSimpleName());
        }
    }

    private static final class Watch {
        final String id;
        final String ruleId;
        boolean reporting;

        Watch(String id, String ruleId) {
            this.id = id;
            this.ruleId = ruleId;
        }
    }

    private static final class JulCapture extends Handler {
        private final SimpleFormatter formatter = new SimpleFormatter();

        @Override
        public void publish(LogRecord record) {
            Watch watch = CURRENT.get();
            if (watch == null || watch.reporting || !isLoggable(record)) {
                return;
            }
            watch.reporting = true;
            try {
                report(watch, record.getMillis(), record.getLevel() + " " + record.getLoggerName()
                        + " [" + watch.ruleId + "] " + formatter.formatMessage(record));
            } catch (RuntimeException | LinkageError ex) {
                warn(ex);
            } finally {
                watch.reporting = false;
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    private static final class LogbackCapture {
        private final Object context;
        private final Object root;
        private final Class<?> appender;
        private final Method getAppender;
        private final Method addAppender;
        private final Method getLoggerList;
        private final Method isAdditive;
        private final Method timestamp;
        private final Method level;
        private final Method loggerName;
        private final Method message;

        LogbackCapture(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> loggerFactory = Class.forName("org.slf4j.LoggerFactory", false, loader);
            Class<?> loggerContext = Class.forName("ch.qos.logback.classic.LoggerContext", false, loader);
            Class<?> logger = Class.forName("ch.qos.logback.classic.Logger", false, loader);
            Class<?> event = Class.forName("ch.qos.logback.classic.spi.ILoggingEvent", false, loader);
            appender = Class.forName("ch.qos.logback.core.Appender", false, loader);
            context = loggerFactory.getMethod("getILoggerFactory").invoke(null);
            root = loggerContext.isInstance(context) ? loggerContext.getMethod("getLogger", String.class)
                    .invoke(context, "ROOT") : null;
            getAppender = logger.getMethod("getAppender", String.class);
            addAppender = logger.getMethod("addAppender", appender);
            getLoggerList = loggerContext.getMethod("getLoggerList");
            isAdditive = logger.getMethod("isAdditive");
            timestamp = event.getMethod("getTimeStamp");
            level = event.getMethod("getLevel");
            loggerName = event.getMethod("getLoggerName");
            message = event.getMethod("getFormattedMessage");
        }

        void install() throws ReflectiveOperationException {
            if (root == null || getAppender.invoke(root, APPENDER_NAME) != null) {
                return;
            }
            synchronized (root) {
                if (getAppender.invoke(root, APPENDER_NAME) != null) {
                    return;
                }
                // 只追加旁路 Appender，沿用业务现有的级别、Logger 和已有输出。
                Object capture = Proxy.newProxyInstance(appender.getClassLoader(), new Class<?>[]{appender},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "doAppend":
                                    publish(args[0]);
                                    return null;
                                case "getName":
                                case "toString":
                                    return APPENDER_NAME;
                                case "isStarted":
                                    return true;
                                case "equals":
                                    return proxy == args[0];
                                case "hashCode":
                                    return System.identityHashCode(proxy);
                                case "getContext":
                                    return context;
                                default:
                                    return null;
                            }
                        });
                for (Object logger : (Iterable<?>) getLoggerList.invoke(context)) {
                    if (logger != root && !Boolean.TRUE.equals(isAdditive.invoke(logger))
                            && getAppender.invoke(logger, APPENDER_NAME) == null) {
                        addAppender.invoke(logger, capture);
                    }
                }
                addAppender.invoke(root, capture);
            }
        }

        private void publish(Object event) {
            Watch watch = CURRENT.get();
            if (watch == null || watch.reporting) {
                return;
            }
            watch.reporting = true;
            try {
                report(watch, (Long) timestamp.invoke(event), level.invoke(event) + " " + loggerName.invoke(event)
                        + " [" + watch.ruleId + "] " + message.invoke(event));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                warn(ex);
            } finally {
                watch.reporting = false;
            }
        }
    }
}
