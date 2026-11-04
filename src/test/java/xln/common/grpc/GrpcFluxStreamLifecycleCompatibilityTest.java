package xln.common.grpc;

import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
public class GrpcFluxStreamLifecycleCompatibilityTest {

    @Test
    public void terminalChannelDoesNotRegisterReconnectWatcherAfterError() {
        var channel = mock(ManagedChannel.class);
        when(channel.isShutdown()).thenReturn(true);
        when(channel.getState(anyBoolean())).thenReturn(ConnectivityState.SHUTDOWN);
        StreamObserver<String> requests = mock(StreamObserver.class);
        var stream = new GrpcFluxStream<String, String>(channel, "terminal-fixture", true) { };
        var connection = stream.initStreamSink(() -> requests).connect();
        try {
            stream.onError(new IllegalStateException("synthetic terminal stream error"));

            verify(channel, never()).notifyWhenStateChanged(any(), any());
        } finally {
            connection.dispose();
        }
    }

    @Test
    public void reconnectCallbackStopsWhenChannelTransitionsToShutdown() throws Exception {
        var state = new AtomicReference<>(ConnectivityState.CONNECTING);
        var callback = new AtomicReference<Runnable>();
        var channel = mock(ManagedChannel.class);
        when(channel.isShutdown()).thenAnswer(invocation -> state.get() == ConnectivityState.SHUTDOWN);
        when(channel.getState(anyBoolean())).thenAnswer(invocation -> state.get());
        doAnswer(invocation -> {
            callback.set(invocation.getArgument(1));
            return null;
        }).when(channel).notifyWhenStateChanged(eq(ConnectivityState.CONNECTING), any(Runnable.class));
        StreamObserver<String> requests = mock(StreamObserver.class);
        var stream = new GrpcFluxStream<String, String>(channel, "transition-fixture", true) { };
        var connection = stream.initStreamSink(() -> requests).connect();
        var worker = Executors.newSingleThreadExecutor();
        try {
            stream.onError(new IllegalStateException("synthetic active stream error"));
            assertNotNull(callback.get(), "an active connecting channel must install its initial watcher");
            verify(channel).notifyWhenStateChanged(eq(ConnectivityState.CONNECTING), any(Runnable.class));
            var initialCallback = callback.get();
            state.set(ConnectivityState.SHUTDOWN);

            worker.submit(() -> {
                // Interrupt only this worker so the old callback cannot wait in its retry sleep.
                Thread.currentThread().interrupt();
                try {
                    initialCallback.run();
                } finally {
                    Thread.interrupted();
                }
            }).get(1, TimeUnit.SECONDS);

            verify(channel).notifyWhenStateChanged(eq(ConnectivityState.CONNECTING), any(Runnable.class));
        } finally {
            try {
                connection.dispose();
            } finally {
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
            }
        }
    }
}
