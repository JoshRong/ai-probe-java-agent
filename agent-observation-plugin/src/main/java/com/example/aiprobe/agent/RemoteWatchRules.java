package com.example.aiprobe.agent;

import java.util.concurrent.CountDownLatch;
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
import org.apache.skywalking.apm.dependencies.io.grpc.stub.ClientCalls;
import org.apache.skywalking.apm.dependencies.io.grpc.stub.StreamObserver;

final class RemoteWatchRules {
    private static final ILog LOG = LogManager.getLogger(RemoteWatchRules.class);
    private static final MethodDescriptor<Struct, StringValue> SUBSCRIBE =
            MethodDescriptor.<Struct, StringValue>newBuilder()
                    .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                    .setFullMethodName(MethodDescriptor.generateFullMethodName("aiprobe.v1.WatchRulesService", "Subscribe"))
                    .setRequestMarshaller(ProtoUtils.marshaller(Struct.getDefaultInstance()))
                    .setResponseMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .build();

    private RemoteWatchRules() {
    }

    static void subscribe(Consumer<String> apply) throws InterruptedException {
        // 长连接复用 SkyWalking 已建立的 OAP 通道。重连时重新取当前通道。
        GRPCChannelManager manager = ServiceManager.INSTANCE.findService(GRPCChannelManager.class);
        Channel channel = manager == null ? null : manager.getChannel();
        if (channel == null) {
            throw Status.UNAVAILABLE.withDescription("SkyWalking gRPC channel is not ready").asRuntimeException();
        }
        Struct request = Struct.newBuilder()
                .putFields("service_name", Value.newBuilder().setStringValue(Config.Agent.SERVICE_NAME).build())

                .build();
        CountDownLatch ended = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        ClientCall<Struct, StringValue> call = channel.newCall(SUBSCRIBE, CallOptions.DEFAULT);
        try {
            StreamObserver<Struct> outbound = ClientCalls.asyncBidiStreamingCall(call, new StreamObserver<StringValue>() {
                @Override
                public void onNext(StringValue content) {
                    // 在解析和去重之前记录收到推送，避免把接收与规则生效混在一起。
                    LOG.info("Line watch rules push received from OAP for service " + Config.Agent.SERVICE_NAME);
                    apply.accept(content.getValue());
                }

                @Override
                public void onError(Throwable cause) {
                    error.set(cause);
                    ended.countDown();
                }

                @Override
                public void onCompleted() {
                    ended.countDown();
                }
            });
            // 订阅时只发送服务名。保持上行打开，无需版本上报。
            outbound.onNext(request);
            ended.await();
        } finally {
            call.cancel("Watch rules subscription ended", null);
        }
        if (error.get() != null) {
            throw Status.fromThrowable(error.get()).asRuntimeException();
        }
    }
}