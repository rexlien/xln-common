package xln.common.etcd;

import io.grpc.ClientCall;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.service.EtcdClient;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
public class WatchManagerLifecycleCompatibilityTest {

    @Test
    public void shutdownTerminatesStartedWatchExecutor() throws Exception {
        var channel = mock(ManagedChannel.class);
        when(channel.getState(true)).thenReturn(ConnectivityState.IDLE);
        doReturn(mock(ClientCall.class)).when(channel).newCall(any(), any());
        var client = mock(EtcdClient.class);
        when(client.getChannel()).thenReturn(channel);
        var manager = new WatchManager(client);
        var executor = (ExecutorService) ReflectionTestUtils.getField(manager, "serializeExecutor");
        assertNotNull(executor);
        try {
            assertEquals("started", executor.submit(() -> "started").get(1, TimeUnit.SECONDS));
            assertFalse(executor.isShutdown());

            manager.shutdown();

            assertTrue(executor.isShutdown(), "WatchManager must shut down the worker it owns");
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS), "the started watch worker must terminate");
        } finally {
            try {
                manager.shutdown();
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
            }
        }
    }
}
