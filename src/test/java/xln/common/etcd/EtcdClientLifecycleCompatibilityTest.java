package xln.common.etcd;

import com.google.protobuf.ByteString;
import etcdserverpb.KVGrpc;
import etcdserverpb.LeaseGrpc;
import etcdserverpb.Rpc;
import etcdserverpb.WatchGrpc;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import mvccpb.Kv;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.config.CommonConfig;
import xln.common.config.EtcdConfig;
import xln.common.proxy.EndPoint;
import xln.common.service.EtcdClient;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
public class EtcdClientLifecycleCompatibilityTest {

    @Test
    public void localGeneratedServicesWorkAndContextCloseTerminatesClientResources() throws Exception {
        var streamsReady = new CountDownLatch(2);
        var watchCancelled = new CountDownLatch(1);
        var observedKey = new AtomicReference<ByteString>();
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new KVGrpc.KVImplBase() {
                    @Override
                    public void range(Rpc.RangeRequest request, StreamObserver<Rpc.RangeResponse> response) {
                        observedKey.set(request.getKey());
                        response.onNext(Rpc.RangeResponse.newBuilder().setCount(1).addKvs(
                                Kv.KeyValue.newBuilder().setKey(request.getKey())
                                        .setValue(ByteString.copyFromUtf8("synthetic-value"))).build());
                        response.onCompleted();
                    }
                })
                .addService(new LeaseGrpc.LeaseImplBase() {
                    @Override
                    public StreamObserver<Rpc.LeaseKeepAliveRequest> leaseKeepAlive(
                            StreamObserver<Rpc.LeaseKeepAliveResponse> response) {
                        streamsReady.countDown();
                        return new StreamObserver<>() {
                            @Override
                            public void onNext(Rpc.LeaseKeepAliveRequest request) {
                                response.onNext(Rpc.LeaseKeepAliveResponse.newBuilder()
                                        .setID(request.getID()).setTTL(20).build());
                            }

                            @Override
                            public void onError(Throwable error) { }

                            @Override
                            public void onCompleted() {
                                response.onCompleted();
                            }
                        };
                    }
                })
                .addService(new WatchGrpc.WatchImplBase() {
                    @Override
                    public StreamObserver<Rpc.WatchRequest> watch(StreamObserver<Rpc.WatchResponse> response) {
                        ((ServerCallStreamObserver<Rpc.WatchResponse>) response)
                                .setOnCancelHandler(watchCancelled::countDown);
                        streamsReady.countDown();
                        return new StreamObserver<>() {
                            @Override
                            public void onNext(Rpc.WatchRequest request) { }

                            @Override
                            public void onError(Throwable error) { }

                            @Override
                            public void onCompleted() {
                                // Keep this response open to require bounded client-side cancellation.
                            }
                        };
                    }
                }).build().start();
        var context = new GenericApplicationContext();
        EtcdClient client = null;
        ExecutorService watchExecutor = null;
        try {
            var config = new EtcdConfig().setEndPoint(new EndPoint("synthetic-local",
                    List.of("127.0.0.1:" + server.getPort())));
            context.registerBean(CommonAnnotationBeanPostProcessor.class);
            context.registerBean(EtcdClient.class, () -> {
                try {
                    return new EtcdClient(config, new CommonConfig());
                } catch (Exception failure) {
                    throw new IllegalStateException("local etcd client initialization failed", failure);
                }
            });
            context.refresh();
            client = context.getBean(EtcdClient.class);
            watchExecutor = (ExecutorService) ReflectionTestUtils.getField(client.getWatchManager(), "serializeExecutor");

            assertTrue(streamsReady.await(3, TimeUnit.SECONDS), "both generated local stream services must be ready");
            assertEquals(ByteString.copyFromUtf8("synthetic-value"),
                    client.getKvManager().get("synthetic-key").block(Duration.ofSeconds(3)));
            assertEquals(ByteString.copyFromUtf8("synthetic-key"), observedKey.get());
            assertFalse(client.getChannel().isShutdown());
            assertFalse(client.getScheduler().isShutdown());

            context.close();

            assertTrue(client.getChannel().isShutdown(), "Jakarta destruction must close the client channel");
            assertTrue(client.getChannel().awaitTermination(2, TimeUnit.SECONDS));
            assertTrue(watchCancelled.await(2, TimeUnit.SECONDS), "client shutdown must cancel the open watch response");
            assertTrue(client.getScheduler().isShutdown(), "Jakarta destruction must close the keepalive scheduler");
            assertTrue(client.getScheduler().awaitTermination(2, TimeUnit.SECONDS));
        } finally {
            var ownedClient = client;
            var ownedWatchExecutor = watchExecutor;
            assertAll("independent local resource cleanup",
                    context::close,
                    () -> {
                        if (ownedClient != null) {
                            ownedClient.getChannel().shutdownNow();
                            assertTrue(ownedClient.getChannel().awaitTermination(2, TimeUnit.SECONDS));
                        }
                    },
                    () -> {
                        if (ownedClient != null) {
                            ownedClient.getScheduler().shutdownNow();
                            assertTrue(ownedClient.getScheduler().awaitTermination(2, TimeUnit.SECONDS));
                        }
                    },
                    () -> {
                        if (ownedWatchExecutor != null) {
                            ownedWatchExecutor.shutdownNow();
                            assertTrue(ownedWatchExecutor.awaitTermination(2, TimeUnit.SECONDS));
                        }
                    },
                    () -> {
                        server.shutdownNow();
                        assertTrue(server.awaitTermination(2, TimeUnit.SECONDS));
                    });
        }
    }
}
