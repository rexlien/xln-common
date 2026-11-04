package xln.common.etcd;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import xln.common.Context;
import xln.common.config.EtcdConfig;
import xln.common.grpc.GrpcFluxStream;
import xln.common.service.EtcdClient;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
public class ConfigStoreLifecycleCompatibilityTest {

    @Test
    public void contextCloseCancelsConnectionEventSubscription() {
        var events = Sinks.many().multicast().<GrpcFluxStream.ConnectionEvent>directBestEffort();
        var watches = mock(WatchManager.class);
        when(watches.getConnectionEventSource()).thenReturn(events.asFlux());
        var client = mock(EtcdClient.class);
        when(client.getWatchManager()).thenReturn(watches);
        when(client.getKvManager()).thenReturn(mock(KVManager.class));
        var context = new GenericApplicationContext();
        try {
            context.registerBean(CommonAnnotationBeanPostProcessor.class);
            context.registerBean(ConfigStore.class, () -> new ConfigStore(new EtcdConfig(), client,
                    mock(Context.class), mock(MeterRegistry.class)));
            context.refresh();
            assertEquals(1, events.currentSubscriberCount(), "ConfigStore must consume connection events while active");

            context.close();

            assertEquals(0, events.currentSubscriberCount(), "context close must detach the connection-event listener");
            assertEquals(Sinks.EmitResult.FAIL_ZERO_SUBSCRIBER,
                    events.tryEmitNext(GrpcFluxStream.ConnectionEvent.DISCONNECTED),
                    "post-close events must have no listener that could submit work to the stopped executor");
        } finally {
            try {
                context.close();
            } finally {
                events.tryEmitComplete();
            }
        }
    }

    @Test
    public void contextCloseDisposesWatchSubscribersAndTerminatesOwnedExecutor() throws Exception {
        var watches = mock(WatchManager.class);
        when(watches.getConnectionEventSource()).thenReturn(Flux.never());
        var client = mock(EtcdClient.class);
        when(client.getWatchManager()).thenReturn(watches);
        when(client.getKvManager()).thenReturn(mock(KVManager.class));
        var subscriber = mock(Disposable.class);
        ExecutorService executor = null;
        var context = new GenericApplicationContext();
        try {
            context.registerBean(CommonAnnotationBeanPostProcessor.class);
            context.registerBean(ConfigStore.class, () -> new ConfigStore(new EtcdConfig(), client,
                    mock(Context.class), mock(MeterRegistry.class)));
            context.refresh();
            var store = context.getBean(ConfigStore.class);
            var subscribers = new ConcurrentHashMap<Long, Disposable>();
            subscribers.put(7L, subscriber);
            ReflectionTestUtils.setField(store, "subscribers", subscribers);
            executor = (ExecutorService) ReflectionTestUtils.getField(store, "serializeExecutor");
            assertNotNull(executor);
            assertEquals("started", executor.submit(() -> "started").get(1, TimeUnit.SECONDS));
            verify(subscriber, never()).dispose();

            context.close();

            verify(subscriber).dispose();
            assertTrue(subscribers.isEmpty());
            assertTrue(executor.isShutdown(), "Jakarta destruction must shut down ConfigStore's executor");
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        } finally {
            try {
                context.close();
            } finally {
                if (executor != null) {
                    executor.shutdownNow();
                    assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
                }
            }
        }
    }
}
