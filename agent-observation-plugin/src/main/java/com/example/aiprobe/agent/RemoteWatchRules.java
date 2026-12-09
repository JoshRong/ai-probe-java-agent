package com.example.aiprobe.agent;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.skywalking.apm.agent.core.boot.ServiceManager;
import org.apache.skywalking.apm.agent.core.conf.Config;
import org.apache.skywalking.apm.agent.core.remote.GRPCChannelManager;
import org.apache.skywalking.apm.agent.core.logging.api.ILog;
import org.apache.skywalking.apm.agent.core.logging.api.LogManager;
import org.apache.skywalking.apm.dependencies.com.google.protobuf.StringValue;
import org.apache.skywalking.apm.dependencies.com.google.protobuf.Struct;
import org.apache.skywalking.apm.dependencies.com.google.protobuf.Value;
import org.apache.skywalking.apm.dependencies.io.grpc.CallOptions;
import org.apache.skywalking.apm.dependencies.io.grpc.Channel;
import org.apache.skywalking.apm.dependencies.io.grpc.ClientCall;
import org.apache.skywalking.apm.dependencies.io.grpc.MethodDescriptor;
import org.apache.skywalking.apm.dependencies.io.grpc.Status;
import org.apache.skywalking.apm.dependencies.io.grpc.protobuf.ProtoUtils;
import org.apache.skywalking.apm.dependencies.io.grpc.stub.ClientCallStreamObserver;
import org.apache.skywalking.apm.dependencies.io.grpc.stub.ClientCalls;
import org.apache.skywalking.apm.dependencies.io.grpc.stub.ClientResponseObserver;
import org.apache.skywalking.apm.dependencies.io.grpc.stub.StreamObserver;

final class RemoteWatchRules {
    private static final ILog LOG = LogManager.getLogger(RemoteWatchRules.class);
    private static final MethodDescriptor<Struct, StringValue> SUBSCRIBE =
            method("Subscribe", MethodDescriptor.MethodType.BIDI_STREAMING);
    private static final MethodDescriptor<Struct, StringValue> GET_RULES =
            method("GetRules", MethodDescriptor.MethodType.UNARY);

    private RemoteWatchRules() {
    }

    private static MethodDescriptor<Struct, StringValue> method(String name, MethodDescriptor.MethodType type) {
        return MethodDescriptor.<Struct, StringValue>newBuilder()
                .setType(type)
                .setFullMethodName(MethodDescriptor.generateFullMethodName("aiprobe.v1.WatchRulesService", name))
                .setRequestMarshaller(ProtoUtils.marshaller(Struct.getDefaultInstance()))
                .setResponseMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                .build();
    }

    private static Channel currentChannel() {
        // 每次重连或拉取都使用 SkyWalking 当前的 OAP 通道。
        GRPCChannelManager manager = ServiceManager.INSTANCE.findService(GRPCChannelManager.class);
        Channel channel = manager == null ? null : manager.getChannel();
        if (channel == null) {
            throw Status.UNAVAILABLE.withDescription("SkyWalking gRPC channel is not ready").asRuntimeException();
        }
        return channel;
    }

    private static Struct request() {
        return Struct.newBuilder()
                .putFields("service_name", Value.newBuilder().setStringValue(Config.Agent.SERVICE_NAME).build())
                .build();
    }

    static String fetch() {
        return ClientCalls.blockingUnaryCall(currentChannel(), GET_RULES,
                CallOptions.DEFAULT.withDeadlineAfter(3, TimeUnit.SECONDS), request()).getValue();
    }

    static void subscribe(Consumer<String> apply) throws InterruptedException {
        CountDownLatch ended = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        ClientCall<Struct, StringValue> call = currentChannel().newCall(SUBSCRIBE, CallOptions.DEFAULT);
        try {
            StreamObserver<Struct> outbound = ClientCalls.asyncBidiStreamingCall(call, new ClientResponseObserver<Struct, StringValue>() {
                private ClientCallStreamObserver<Struct> stream;

                @Override
                public void beforeStart(ClientCallStreamObserver<Struct> requestStream) {
                    stream = requestStream;
                    // 启动时只接收首包，之后在规则处理返回时显式请求下一包。
                    stream.disableAutoRequestWithInitial(1);
                }

                @Override
                public void onNext(StringValue content) {
                    String rules = content.getValue();
                    String revision = Integer.toHexString(rules.hashCode());
                    // 在解析和去重之前记录收到推送，避免把接收与规则生效混在一起。
                    LOG.info("Line watch rules push received from OAP for service " + Config.Agent.SERVICE_NAME
                            + ", revision=" + revision);
                    apply.accept(rules);
                    stream.request(1);
                    LOG.info("Line watch rules requested next update for service " + Config.Agent.SERVICE_NAME
                            + ", after revision=" + revision);
                }

                @Override
                public void onError(Throwable cause) {
                    error.set(cause);
                    ended.countDown();
                }

                @Override
                public void onCompleted() {
                    LOG.info("Line watch rules subscription completed for service " + Config.Agent.SERVICE_NAME);
                    ended.countDown();
                }
            });
            // 订阅时只发送服务名。保持上行打开，无需版本上报。
            outbound.onNext(request());
            ended.await();
        } finally {
            call.cancel("Watch rules subscription ended", null);
        }
        if (error.get() != null) {
            throw Status.fromThrowable(error.get()).asRuntimeException();
        }
    }
}
