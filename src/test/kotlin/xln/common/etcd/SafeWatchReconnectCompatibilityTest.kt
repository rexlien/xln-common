package xln.common.etcd

import com.google.protobuf.ByteString
import etcdserverpb.Rpc
import io.grpc.ClientCall
import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.Status
import kotlinx.coroutines.runBlocking
import mvccpb.Kv
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.test.util.ReflectionTestUtils
import reactor.core.publisher.Mono
import xln.common.grpc.GrpcFluxStream
import xln.common.service.EtcdClient
import xln.common.utils.FluxSinkPair
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Timeout(10)
class SafeWatchReconnectCompatibilityTest {

    @Test
    fun reconnectSnapshotRetriesTransientFailureBeforeRecreatingSameWatch(): Unit = runBlocking {
        val key = ByteString.copyFromUtf8("snapshot-retry/value")
        val snapshotValue = ByteString.copyFromUtf8("before-election")
        val fresh = ByteString.copyFromUtf8("fresh-台北-${UUID.randomUUID()}")
        val requests = CopyOnWriteArrayList<Rpc.WatchRequest>()
        val recreated = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val rangeCalls = AtomicInteger()
        val snapshots = CopyOnWriteArrayList<Rpc.RangeResponse>()
        val delivered = CopyOnWriteArrayList<Rpc.WatchResponse>()
        val channel = mock(ManagedChannel::class.java)
        `when`(channel.getState(true)).thenReturn(ConnectivityState.IDLE)
        @Suppress("UNCHECKED_CAST")
        val call = mock(ClientCall::class.java) as ClientCall<Rpc.WatchRequest, Rpc.WatchResponse>
        doReturn(call).`when`(channel).newCall<Rpc.WatchRequest, Rpc.WatchResponse>(any(), any())
        doAnswer { invocation ->
            val request = invocation.getArgument<Rpc.WatchRequest>(0)
            requests.add(request)
            if (request.hasCreateRequest() && request.createRequest.startRevision == 21L) {
                recreated.countDown()
            }
            null
        }.`when`(call).sendMessage(any())
        val client = mock(EtcdClient::class.java)
        val kv = mock(KVManager::class.java)
        `when`(client.channel).thenReturn(channel)
        `when`(client.kvManager).thenReturn(kv)
        `when`(client.timeoutMillis).thenReturn(2000L)
        `when`(kv.get(any(Rpc.RangeRequest::class.java))).thenAnswer {
            when (rangeCalls.incrementAndGet()) {
                2 -> Mono.error<Rpc.RangeResponse>(Status.UNAVAILABLE
                    .withDescription("controlled election before a leader is ready").asRuntimeException())
                else -> Mono.just(Rpc.RangeResponse.newBuilder()
                    .setHeader(Rpc.ResponseHeader.newBuilder().setRevision(if (rangeCalls.get() == 1) 10L else 20L))
                    .setCount(1).addKvs(Kv.KeyValue.newBuilder().setKey(key).setValue(snapshotValue)).build())
            }
        }
        val manager = WatchManager(client)
        `when`(client.watchManager).thenReturn(manager)
        val executor = ReflectionTestUtils.getField(manager, "serializeExecutor") as ExecutorService
        @Suppress("UNCHECKED_CAST")
        val stream = ReflectionTestUtils.getField(manager, "watchStream") as
            GrpcFluxStream<Rpc.WatchRequest, Rpc.WatchResponse>
        @Suppress("UNCHECKED_CAST")
        val connectionEvents = ReflectionTestUtils.getField(stream, "connectionEventFlux") as
            FluxSinkPair<GrpcFluxStream.ConnectionEvent>
        try {
            val watch = manager.safeWatch("snapshot-retry/", true, true, true,
                { snapshots.add(it) }, { delivered.add(it) }, { disconnected.countDown() }, withPrevKv = true)
            assertEquals(listOf(10L), snapshots.map { it.header.revision })
            assertEquals(watch.watchID, requests.single().createRequest.watchId)
            assertEquals(11L, requests.single().createRequest.startRevision)

            // Drive the manager's real disconnect event while the transport itself remains mocked.
            connectionEvents.sink.next(GrpcFluxStream.ConnectionEvent.DISCONNECTED)
            assertTrue(disconnected.await(1, TimeUnit.SECONDS), "Disconnect must unsubscribe the original watch callback")
            executor.submit {}.get(1, TimeUnit.SECONDS)
            stream.onReconnected()

            assertTrue(recreated.await(3, TimeUnit.SECONDS),
                "One transient reconnect snapshot failure must not permanently strand the same owning watch; " +
                    "Range calls=${rangeCalls.get()}, snapshot revisions=${snapshots.map { it.header.revision }}, " +
                    "create revisions=${requests.map { it.createRequest.startRevision }}")
            assertEquals(3, rangeCalls.get(), "Reconnect must issue a new Range after the failed RPC")
            assertEquals(listOf(10L, 20L), snapshots.map { it.header.revision })
            assertEquals(2, requests.size)
            val rewatch = requests.last().createRequest
            assertEquals(watch.watchID, rewatch.watchId)
            assertEquals(21L, rewatch.startRevision)
            assertEquals(key.toStringUtf8().substringBeforeLast('/') + "/", rewatch.key.toStringUtf8())
            assertTrue(rewatch.prevKv)
            val response = Rpc.WatchResponse.newBuilder().setWatchId(watch.watchID)
                .setHeader(Rpc.ResponseHeader.newBuilder().setRevision(21))
                .addEvents(Kv.Event.newBuilder().setType(Kv.Event.EventType.PUT)
                    .setKv(Kv.KeyValue.newBuilder().setKey(key).setValue(fresh).setModRevision(21))
                    .setPrevKv(Kv.KeyValue.newBuilder().setKey(key).setValue(snapshotValue))).build()
            stream.onNext(response)
            val event = delivered.single().eventsList.single()
            assertEquals(watch.watchID, delivered.single().watchId)
            assertEquals(Kv.Event.EventType.PUT, event.type)
            assertEquals(key, event.kv.key)
            assertEquals(fresh, event.kv.value)
            assertEquals(21L, event.kv.modRevision)
            assertEquals(snapshotValue, event.prevKv.value)
        } finally {
            manager.shutdown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS), "The owned reconnect worker must terminate")
        }
        Unit
    }
}
