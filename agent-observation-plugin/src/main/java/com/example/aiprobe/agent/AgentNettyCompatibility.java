package com.example.aiprobe.agent;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Properties;
import org.apache.skywalking.apm.agent.core.logging.api.ILog;
import org.apache.skywalking.apm.agent.core.logging.api.LogManager;
import org.apache.skywalking.apm.dependencies.io.netty.util.Version;

/** 防止业务 Netty 的版本资源误导 SkyWalking 内置 gRPC 的缓冲区合并策略。 */
final class AgentNettyCompatibility {
    private static final ILog LOG = LogManager.getLogger(AgentNettyCompatibility.class);
    private static final String HANDLER =
            "org.apache.skywalking.apm.dependencies.io.grpc.netty.GrpcHttp2ConnectionHandler";

    private AgentNettyCompatibility() {
    }

    static void initialize() {
        try {
            // 只读 Agent 自己的 JAR，不能从业务 classpath 获取同名 pom.properties。
            URL jar = Version.class.getProtectionDomain().getCodeSource().getLocation();
            try (URLClassLoader resources = new URLClassLoader(new URL[] {jar}, null)) {
                Properties buffer = new Properties();
                try (InputStream in = resources.getResourceAsStream(
                        "META-INF/maven/io.netty/netty-buffer/pom.properties")) {
                    if (in == null) {
                        return;
                    }
                    buffer.load(in);
                }
                String version = buffer.getProperty("version", "");
                // 仅对已知使用新版合并逻辑的 4.1.x 生效，保留旧 Agent 原本的兼容分支。
                String[] parts = version.split("[.]");
                if (parts.length < 3 || !"4".equals(parts[0]) || !"1".equals(parts[1])
                        || Integer.parseInt(parts[2]) < 111) {
                    return;
                }

                // gRPC 只在该类首次初始化时通过 TCCL 枚举 META-INF/io.netty.versions.properties。
                // 临时隔离版本资源，类本身仍由原 Agent 加载器定义，不创建第二份 Netty 类型。
                Thread thread = Thread.currentThread();
                ClassLoader previous = thread.getContextClassLoader();
                try {
                    thread.setContextClassLoader(resources);
                    Class.forName(HANDLER, true, Version.class.getClassLoader());
                } finally {
                    thread.setContextClassLoader(previous);
                }
                LOG.info("Initialized SkyWalking gRPC with isolated Netty metadata, netty-buffer=" + version);
            }
        } catch (IOException | ClassNotFoundException | RuntimeException | LinkageError ex) {
            // 其他 Agent 打包形式不应阻塞业务应用启动。
            LOG.warn("Could not isolate SkyWalking Netty metadata: " + ex);
        }
    }
}
