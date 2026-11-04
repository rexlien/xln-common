package xln.common.etcd

import com.github.dockerjava.api.model.ExposedPort
import com.google.protobuf.Any
import com.google.protobuf.ByteString
import com.google.protobuf.BytesValue
import com.google.protobuf.StringValue
import etcdserverpb.KVGrpc
import etcdserverpb.MaintenanceGrpc
import etcdserverpb.Rpc
import io.github.oshai.kotlinlogging.KotlinLogging
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.function.Executable
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor
import org.springframework.context.support.GenericApplicationContext
import org.springframework.test.util.ReflectionTestUtils
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Mono
import reactor.core.Disposable
import mvccpb.Kv
import xln.common.grpc.GrpcFluxStream
import xln.common.config.CommonConfig
import xln.common.config.EtcdConfig
import xln.common.proto.task.DTaskOuterClass.DTask
import xln.common.proto.task.DTaskOuterClass.ScheduleConfig
import xln.common.proxy.EndPoint
import xln.common.service.EtcdClient
import java.net.URI
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentSkipListSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

@Timeout(value = 120, unit = TimeUnit.SECONDS)
class EtcdServiceContainerTest {

    @Test
    fun owningKvManagerPreservesCrudCasBinaryMessagesAndCounterConvention() {
        runBlocking {
            EtcdFixture().use { fixture ->
                val kv = fixture.kv
                val ownedPrefix = fixture.prefix + "owned/"
                val crudKey = fixture.key("owned/crud")
                val casKey = fixture.key("owned/cas")
                val messageKey = fixture.key("owned/message")
                val counterKey = fixture.key("owned/counter")
                val rangeA = fixture.key("owned/range/a")
                val rangeB = fixture.key("owned/range/b")
                val siblingKey = fixture.key("sibling/value")
                val original = ByteString.copyFromUtf8("原始值 café \u0000")
                val replacement = ByteString.copyFromUtf8("更新值 ✓")
                val siblingValue = ByteString.copyFromUtf8("separate namespace")

                log.info { "Asserting owning etcd CRUD and CAS for ${fixture.prefix}" }
                kv.put(siblingKey, siblingValue).awaitResult()
                assertNull(kv.get(crudKey).awaitOptional())
                assertEquals(0L, kv.getRaw(crudKey).awaitResult().count)
                val firstPut = kv.put(crudKey, original).awaitResult()
                assertEquals(original, kv.get(crudKey).awaitResult())
                val created = kv.getRaw(crudKey).awaitResult().getKvs(0)
                assertEquals(ByteString.copyFromUtf8(crudKey), created.key)
                assertEquals(original, created.value)
                assertEquals(1L, created.version)
                assertEquals(firstPut.header.revision, created.createRevision)
                assertEquals(created.createRevision, created.modRevision)
                val overwrite = kv.put(KVManager.PutOptions().withKey(crudKey)
                    .withValue(replacement).withPrevKV(true)).awaitResult()
                assertEquals(created, overwrite.prevKv)
                val updated = kv.getRaw(crudKey).awaitResult().getKvs(0)
                assertEquals(replacement, updated.value)
                assertEquals(2L, updated.version)
                assertEquals(created.createRevision, updated.createRevision)
                assertEquals(overwrite.header.revision, updated.modRevision)
                assertTrue(updated.modRevision > created.modRevision)
                assertEquals(1L, kv.delete(crudKey).awaitResult().deleted)
                assertEquals(0L, kv.delete(crudKey).awaitResult().deleted)
                assertNull(kv.get(crudKey).awaitOptional())

                assertTrue(kv.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                    .withKey(casKey).withValue(original)).putIfAbsent()).awaitResult().succeeded)
                val beforeCas = kv.getRaw(casKey).awaitResult().getKvs(0)
                assertEquals(1L, beforeCas.version)
                assertFalse(kv.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                    .withKey(casKey).withValue(replacement)).putIfAbsent()).awaitResult().succeeded)
                assertEquals(beforeCas, kv.getRaw(casKey).awaitResult().getKvs(0))
                assertFalse(kv.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                    .withKey(casKey).withValue(replacement)).putIfSameVersion(2)).awaitResult().succeeded)
                assertEquals(beforeCas, kv.getRaw(casKey).awaitResult().getKvs(0))
                assertTrue(kv.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                    .withKey(casKey).withValue(replacement)).putIfSameVersion(beforeCas.version))
                    .awaitResult().succeeded)
                val afterCas = kv.getRaw(casKey).awaitResult().getKvs(0)
                assertEquals(replacement, afterCas.value)
                assertEquals(2L, afterCas.version)
                assertEquals(beforeCas.createRevision, afterCas.createRevision)
                assertTrue(afterCas.modRevision > beforeCas.modRevision)
                assertFalse(kv.transactDelete(casKey, KVManager.TransactDelete()
                    .enableCompareVersion(beforeCas.version)).awaitResult().succeeded)
                assertEquals(afterCas, kv.getRaw(casKey).awaitResult().getKvs(0))
                val deletedCas = kv.transactDelete(casKey, KVManager.TransactDelete()
                    .enableCompareCreateRevision(afterCas.createRevision)
                    .enableCompareVersion(afterCas.version)).awaitResult()
                assertTrue(deletedCas.succeeded)
                assertEquals(1L, deletedCas.getResponses(0).responseDeleteRange.deleted)
                assertNull(kv.get(casKey).awaitOptional())

                log.info { "Asserting binary protobuf, ranges and counter convention for ${fixture.prefix}" }
                val message = DTask.newBuilder().setId("task-測試").setCurProgress(3)
                    .setTargetProgress(17).setCreateTime(1700000000123L)
                    .setScheduleConfig(ScheduleConfig.newBuilder().setStart(1700000001000L)
                        .setEnd(1700000099000L))
                    .putInputs("binary", Any.pack(BytesValue.of(ByteString.copyFrom(
                        byteArrayOf(0, 1, -1, 65)))))
                    .putOutputs("result", Any.pack(StringValue.of("輸出 café")))
                    .putDoneActions("finish", Any.pack(StringValue.of("complete"))).build()
                assertNull(kv.getMessage(messageKey, DTask::class.java).awaitOptional())
                kv.putMessage(messageKey, message).awaitResult()
                assertEquals(message, kv.getMessage(messageKey, DTask::class.java).awaitResult())
                assertEquals(message.toByteString(), kv.get(messageKey).awaitResult())
                assertEquals(message.toByteString(), fixture.controlRange(messageKey).getKvs(0).value)
                val nextMessage = message.toBuilder().setCurProgress(4)
                    .putOutputs("second", Any.pack(BytesValue.of(ByteString.copyFromUtf8("next")))).build()
                kv.putMessage(messageKey, nextMessage).awaitResult()
                assertEquals(nextMessage, kv.getMessage(messageKey, DTask::class.java).awaitResult())
                val storedMessage = fixture.controlRange(messageKey).getKvs(0)
                assertEquals(nextMessage.toByteString(), storedMessage.value)
                assertEquals(2L, storedMessage.version)
                assertEquals(1L, kv.delete(messageKey).awaitResult().deleted)
                assertNull(kv.getMessage(messageKey, DTask::class.java).awaitOptional())

                kv.put(rangeB, "second").awaitResult()
                kv.put(rangeA, "first").awaitResult()
                val rangePrefix = ownedPrefix + "range/"
                val range = kv.getPrefix(rangePrefix).awaitResult()
                assertEquals(2L, range.count)
                assertEquals(listOf(rangeA, rangeB), range.kvsList.map { it.key.toStringUtf8() })
                assertEquals(listOf("first", "second"), range.kvsList.map { it.value.toStringUtf8() })
                assertEquals(2L, kv.getPrefixCount(rangePrefix).awaitResult())
                val limited = kv.getPrefix(rangePrefix, 1).awaitResult()
                assertEquals(1, limited.kvsCount)
                assertEquals(ByteString.copyFromUtf8(rangeA), limited.getKvs(0).key)
                assertTrue(limited.more)

                assertEquals(0L, kv.delete(counterKey).awaitResult().deleted)
                assertEquals(0L, kv.inc(counterKey).awaitResult())
                assertEquals(1L, kv.getRaw(counterKey).awaitResult().getKvs(0).version)
                assertEquals(1L, kv.inc(counterKey).awaitResult())
                val counter = fixture.controlRange(counterKey).getKvs(0)
                assertEquals(2L, counter.version)
                assertEquals(ByteString.copyFromUtf8("_ignored"), counter.value)
                for (key in listOf(rangeA, rangeB, counterKey)) {
                    assertEquals(1L, kv.delete(key).awaitResult().deleted)
                }
                assertEquals(0L, kv.getPrefixCount(ownedPrefix).awaitResult())
                assertEquals(siblingValue, kv.get(siblingKey).awaitResult())
                assertEquals(siblingValue, fixture.controlRange(siblingKey).getKvs(0).value)
                assertEquals(1L, kv.getPrefixCount(fixture.prefix + "sibling/").awaitResult())
                log.info { "Owning etcd KV assertions complete for ${fixture.prefix}" }
            }
        }
    }

    @Test
    fun owningWatchDeliversCreatedPutDeleteAndStopsSelectedWatch() = runBlocking {
        EtcdFixture().use { fixture ->
            val watches = fixture.owningClient.watchManager
            val responses = fixture.responses()
            val selectedKey = fixture.key("watch/selected/value")
            val siblingKey = fixture.key("watch/sibling/value")
            val selectedId = fixture.trackWatch(watches.safeStartWatch(WatchManager.WatchOptions(
                fixture.prefix + "watch/selected/").prefixEnd().withPrevKV(true)).awaitEtcd())
            awaitEtcdValue("selected watch creation acknowledgement") {
                responses.firstOrNull { it.watchId == selectedId && it.created }
            }
            val siblingId = fixture.trackWatch(watches.safeStartWatch(WatchManager.WatchOptions(
                fixture.prefix + "watch/sibling/").prefixEnd().withPrevKV(true)).awaitEtcd())
            awaitEtcdValue("sibling watch creation acknowledgement") {
                responses.firstOrNull { it.watchId == siblingId && it.created }
            }
            val first = ByteString.copyFromUtf8("first-${UUID.randomUUID()}")
            val second = ByteString.copyFromUtf8("second-${UUID.randomUUID()}")
            val firstPut = fixture.kv.put(selectedKey, first).awaitEtcd()
            val firstEvent = awaitEtcdValue("correlated first owning watch PUT") {
                responses.filter { it.watchId == selectedId }.flatMap { it.eventsList }
                    .firstOrNull { it.type == Kv.Event.EventType.PUT &&
                        it.kv.key.toStringUtf8() == selectedKey && it.kv.value == first }
            }
            assertEquals(1L, firstEvent.kv.version)
            assertEquals(firstPut.header.revision, firstEvent.kv.modRevision)
            assertFalse(firstEvent.hasPrevKv())
            fixture.kv.put(selectedKey, second).awaitEtcd()
            val updated = awaitEtcdValue("correlated second owning watch PUT with previous KV") {
                responses.filter { it.watchId == selectedId }.flatMap { it.eventsList }
                    .firstOrNull { it.type == Kv.Event.EventType.PUT && it.kv.value == second }
            }
            assertEquals(selectedKey, updated.kv.key.toStringUtf8())
            assertEquals(2L, updated.kv.version)
            assertEquals(firstEvent.kv, updated.prevKv)
            val deleted = fixture.kv.delete(selectedKey).awaitEtcd()
            val deleteEvent = awaitEtcdValue("correlated owning watch DELETE with previous KV") {
                responses.filter { it.watchId == selectedId }.flatMap { it.eventsList }
                    .firstOrNull { it.type == Kv.Event.EventType.DELETE &&
                        it.kv.key.toStringUtf8() == selectedKey }
            }
            assertEquals(deleted.header.revision, deleteEvent.kv.modRevision)
            assertEquals(updated.kv, deleteEvent.prevKv)
            assertTrue(watches.safeStopWatch(selectedId).awaitEtcd())
            awaitEtcdValue("selected server watch cancellation acknowledgement") {
                responses.firstOrNull { it.watchId == selectedId && it.canceled }
            }
            fixture.forgetWatch(selectedId)
            val remainingCommands = ReflectionTestUtils.getField(watches, "watchCommands") as Map<*, *>
            assertFalse(remainingCommands.containsKey(selectedId))
            assertTrue(remainingCommands.containsKey(siblingId))
            val afterCancel = ByteString.copyFromUtf8("cancelled-${UUID.randomUUID()}")
            val siblingNonce = ByteString.copyFromUtf8("sibling-${UUID.randomUUID()}")
            fixture.kv.put(selectedKey, afterCancel).awaitEtcd()
            val siblingPut = fixture.kv.put(siblingKey, siblingNonce).awaitEtcd()
            val siblingEvent = awaitEtcdValue("active sibling watch after selected cancellation") {
                responses.filter { it.watchId == siblingId }.flatMap { it.eventsList }
                    .firstOrNull { it.type == Kv.Event.EventType.PUT && it.kv.value == siblingNonce }
            }
            assertEquals(siblingKey, siblingEvent.kv.key.toStringUtf8())
            assertEquals(siblingPut.header.revision, siblingEvent.kv.modRevision)
            assertTrue(responses.filter { it.watchId == selectedId }.flatMap { it.eventsList }
                .none { it.kv.value == afterCancel }, "Acknowledged cancellation and sibling event form the stream barrier")
            assertTrue(responses.filter { it.watchId == selectedId }.flatMap { it.eventsList }
                .all { it.kv.key.toStringUtf8() == selectedKey })
            assertTrue(responses.filter { it.watchId == siblingId }.flatMap { it.eventsList }
                .all { it.kv.key.toStringUtf8() == siblingKey })
        }
    }

    @Test
    fun safeWatchReinitializesSnapshotAndResumesAfterPrivateEtcdRestart() = runBlocking {
        EtcdFixture(restartable = true).use { fixture ->
            val key = fixture.key("safe/value")
            val sibling = fixture.key("separate/value")
            val original = ByteString.copyFromUtf8("snapshot-${UUID.randomUUID()}")
            val newer = ByteString.copyFromUtf8("before-restart-${UUID.randomUUID()}")
            val fresh = ByteString.copyFromUtf8("after-restart-${UUID.randomUUID()}")
            fixture.kv.put(key, original).awaitEtcd()
            fixture.kv.put(sibling, "isolated").awaitEtcd()
            val snapshots = CopyOnWriteArrayList<Rpc.RangeResponse>()
            val delivered = CopyOnWriteArrayList<Rpc.WatchResponse>()
            val disconnected = CopyOnWriteArrayList<Boolean>()
            val responses = fixture.responses()
            val connections = fixture.connections()
            val result = withTimeout(5000) {
                fixture.owningClient.watchManager.safeWatch(fixture.prefix + "safe/", true, true, true,
                    { snapshots.add(it) }, { delivered.add(it) }, { disconnected.add(true) }, true)
            }
            fixture.trackWatch(result.watchID)
            assertEquals(1, snapshots.size)
            assertEquals(listOf(key), snapshots[0].kvsList.map { it.key.toStringUtf8() })
            assertEquals(original, snapshots[0].getKvs(0).value)
            assertEquals(snapshots[0].header.revision + 1, result.revisionToWatch)
            awaitEtcdValue("safe watch initial created acknowledgement") {
                responses.firstOrNull { it.watchId == result.watchID && it.created }
            }
            fixture.kv.put(key, newer).awaitEtcd()
            val beforeRestart = awaitEtcdValue("safe watch event before restart") {
                delivered.flatMap { it.eventsList }.firstOrNull { it.kv.value == newer }
            }
            assertEquals(original, beforeRestart.prevKv.value)
            val responseMarker = responses.size
            val connectionMarker = connections.size
            val snapshotMarker = snapshots.size
            val disconnectMarker = disconnected.size
            withTimeout(20000) {
                fixture.restartSameContainer()
                awaitEtcdValue("actual DISCONNECTED and RE_CONNECTED signals", 10000) {
                    val currentConnections = connections.drop(connectionMarker)
                    val disconnectIndex = currentConnections.indexOf(GrpcFluxStream.ConnectionEvent.DISCONNECTED)
                    val reconnectIndex = currentConnections.indexOf(GrpcFluxStream.ConnectionEvent.RE_CONNECTED)
                    true.takeIf { disconnectIndex >= 0 && reconnectIndex > disconnectIndex &&
                        disconnected.size > disconnectMarker }
                }
                val snapshot = awaitEtcdValue("safe watch reinitialized snapshot", 10000) {
                    snapshots.drop(snapshotMarker).firstOrNull { it.kvsCount == 1 && it.getKvs(0).value == newer }
                }
                assertEquals(key, snapshot.getKvs(0).key.toStringUtf8())
                assertEquals(2L, snapshot.getKvs(0).version)
                awaitEtcdValue("same watch recreated acknowledgement", 10000) {
                    responses.drop(responseMarker).firstOrNull { it.watchId == result.watchID && it.created }
                }
            }
            val put = fixture.kv.put(key, fresh).awaitEtcd()
            val event = awaitEtcdValue("fresh safe watch nonce after same-container reconnect") {
                delivered.flatMap { it.eventsList }.firstOrNull { it.kv.value == fresh }
            }
            assertEquals(key, event.kv.key.toStringUtf8())
            assertEquals(Kv.Event.EventType.PUT, event.type)
            assertEquals(put.header.revision, event.kv.modRevision)
            assertEquals(3L, event.kv.version)
            assertEquals(newer, event.prevKv.value)
            assertEquals(ByteString.copyFromUtf8("isolated"), fixture.controlRange(sibling).getKvs(0).value)
            assertTrue(withTimeout(5000) { fixture.owningClient.watchManager.safeUnWatch(result.watchID) })
            awaitEtcdValue("safe unwatch server acknowledgement") {
                responses.firstOrNull { it.watchId == result.watchID && it.canceled }
            }
            fixture.forgetWatch(result.watchID)
            val subscribers = ReflectionTestUtils.getField(fixture.owningClient.watchManager, "subscribers") as Map<*, *>
            val commands = ReflectionTestUtils.getField(fixture.owningClient.watchManager, "watchCommands") as Map<*, *>
            assertFalse(subscribers.containsKey(result.watchID))
            assertFalse(commands.containsKey(result.watchID))
        }
    }

    private class PrivateEtcd(image: String) : GenericContainer<PrivateEtcd>(DockerImageName.parse(image))

    private class PrivateEtcdRelay(host: String, backendPort: Int) : AutoCloseable {
        private class Connection(val client: Socket, val backend: Socket) {
            val closed = AtomicBoolean(false)
        }

        private val lock = kotlin.Any()
        private val closed = AtomicBoolean(false)
        private val listener = ServerSocket()
        private val connections = ConcurrentHashMap.newKeySet<Connection>()
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val failures = CopyOnWriteArrayList<Throwable>()
        private var destination: InetSocketAddress? = InetSocketAddress(host, backendPort)
        private val acceptor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "private-etcd-relay-accept")
        }
        private val transfers = Executors.newFixedThreadPool(8) { task ->
            Thread(task, "private-etcd-relay-copy")
        }
        val port: Int get() = listener.localPort

        init {
            try {
                listener.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0))
                listener.soTimeout = 250
                acceptor.execute { acceptConnections() }
            } catch (failure: Throwable) {
                try {
                    close()
                } catch (cleanup: Throwable) {
                    failure.addSuppressed(cleanup)
                }
                try {
                    forceClose()
                } catch (cleanup: Throwable) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }

        fun pause() {
            val active = synchronized(lock) {
                destination = null
                connections.toList()
            }
            active.forEach { closeConnection(it) }
            assertHealthy()
        }

        fun resume(host: String, backendPort: Int) {
            synchronized(lock) {
                check(!closed.get())
                check(destination == null)
                destination = InetSocketAddress(host, backendPort)
            }
            assertHealthy()
        }

        fun assertListening(expectedPort: Int) {
            assertTrue(listener.isBound)
            assertFalse(listener.isClosed)
            assertEquals(expectedPort, listener.localPort)
        }

        fun assertHealthy() {
            assertAll("unexpected private relay failures", failures.map { failure ->
                Executable { throw AssertionError("Private etcd relay worker failed", failure) }
            }.stream())
        }

        private fun acceptConnections() {
            try {
                while (!closed.get()) {
                    val client = try {
                        listener.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    connect(client)
                }
            } catch (failure: IOException) {
                if (!closed.get()) failures.add(failure)
            } catch (failure: Throwable) {
                failures.add(failure)
                throw failure
            }
        }

        private fun connect(client: Socket) {
            val connection = Connection(client, Socket())
            sockets.add(client)
            sockets.add(connection.backend)
            val target = synchronized(lock) {
                if (closed.get() || destination == null) {
                    null
                } else if (connections.size >= 4) {
                    failures.add(IllegalStateException("Private relay exceeded four active socket pairs"))
                    null
                } else {
                    connections.add(connection)
                    destination
                }
            }
            if (target == null) {
                closeConnection(connection)
                return
            }
            try {
                client.soTimeout = 250
                connection.backend.soTimeout = 250
                connection.backend.connect(target, 2000)
                synchronized(lock) {
                    if (closed.get() || connection.closed.get() || destination !== target) {
                        closeConnection(connection)
                        return
                    }
                    transfers.execute { transfer(connection, client, connection.backend) }
                    transfers.execute { transfer(connection, connection.backend, client) }
                }
            } catch (failure: IOException) {
                if (!connection.closed.get() && !closed.get()) failures.add(failure)
                closeConnection(connection)
            } catch (failure: Throwable) {
                failures.add(failure)
                closeConnection(connection)
                throw failure
            }
        }

        private fun transfer(connection: Connection, source: Socket, target: Socket) {
            try {
                val input = source.getInputStream()
                val output = target.getOutputStream()
                val buffer = ByteArray(8192)
                while (!closed.get() && !connection.closed.get()) {
                    val count = try {
                        input.read(buffer)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            } catch (failure: IOException) {
                if (!connection.closed.get() && !closed.get()) failures.add(failure)
            } catch (failure: Throwable) {
                failures.add(failure)
                throw failure
            } finally {
                closeConnection(connection)
            }
        }

        private fun closeConnection(connection: Connection) {
            if (!connection.closed.compareAndSet(false, true)) return
            listOf(connection.client, connection.backend).forEach { socket ->
                try {
                    socket.close()
                } catch (failure: Throwable) {
                    failures.add(failure)
                }
            }
            connections.remove(connection)
        }

        override fun close() {
            synchronized(lock) {
                closed.set(true)
                destination = null
            }
            assertAll("owning private relay cleanup",
                Executable { listener.close() },
                Executable { connections.toList().forEach { closeConnection(it) } },
                Executable { acceptor.shutdown() },
                Executable { transfers.shutdown() },
                Executable { assertTrue(acceptor.awaitTermination(2, TimeUnit.SECONDS)) },
                Executable { assertTrue(transfers.awaitTermination(2, TimeUnit.SECONDS)) },
                Executable { assertTrue(listener.isClosed) },
                Executable { assertTrue(connections.isEmpty()) },
                Executable { assertTrue(sockets.all { it.isClosed }) },
                Executable { assertHealthy() })
        }

        fun forceClose() {
            closed.set(true)
            assertAll("fallback private relay cleanup",
                Executable { listener.close() },
                Executable { assertAll(sockets.map { socket -> Executable { socket.close() } }.stream()) },
                Executable { acceptor.shutdownNow() },
                Executable { transfers.shutdownNow() },
                Executable { assertTrue(acceptor.awaitTermination(2, TimeUnit.SECONDS)) },
                Executable { assertTrue(transfers.awaitTermination(2, TimeUnit.SECONDS)) })
        }
    }

    internal class EtcdFixture(
        private val restartable: Boolean = false,
        private val image: String = ETCD_IMAGE,
        private val serverVersion: String = "3.6.5",
        private val clusterVersion: String? = null,
        platform: String? = null
    ) : AutoCloseable {
        private val network = Network.newNetwork()
        val prefix = "etcd:${UUID.randomUUID()}/"
        private val keys = linkedSetOf<String>()
        private val container = PrivateEtcd(image).apply {
            withNetwork(network)
            platform?.let { selected -> withCreateContainerCmdModifier { it.withPlatform(selected) } }
            withReuse(false)
            withExposedPorts(2379)
            withCommand("/usr/local/bin/etcd", "--name=fixture-private", "--data-dir=/etcd-data",
                "--listen-client-urls=http://0.0.0.0:2379",
                "--advertise-client-urls=http://127.0.0.1:2379",
                "--listen-peer-urls=http://127.0.0.1:2380",
                "--initial-advertise-peer-urls=http://127.0.0.1:2380",
                "--initial-cluster=fixture-private=http://127.0.0.1:2380",
                "--initial-cluster-state=new")
            waitingFor(Wait.forHttp("/health").forPort(2379).forStatusCode(200))
            withStartupTimeout(Duration.ofSeconds(30))
        }
        private val context = GenericApplicationContext()
        private var controlChannel: ManagedChannel? = null
        private val controlChannels = mutableListOf<ManagedChannel>()
        private var backendPort = 0
        private var relay: PrivateEtcdRelay? = null
        private var client: EtcdClient? = null
        private var watchExecutor: ExecutorService? = null
        private val watchIds = ConcurrentSkipListSet<Long>()
        private val subscriptions = mutableListOf<Disposable>()
        private val dependentCleanup = mutableListOf<Executable>()
        lateinit var config: EtcdConfig
            private set
        val kv: KVManager get() = checkNotNull(client).kvManager
        val owningClient: EtcdClient get() = checkNotNull(client)

        init {
            try {
                log.info { "Starting private $image for $prefix" }
                assertTimeoutPreemptively(Duration.ofSeconds(45), Executable { container.start() })
                val host = container.host
                val port = container.getMappedPort(2379)
                backendPort = port
                log.info { "Checking independent HTTP and generated gRPC health for $prefix" }
                controlChannel = controlChannel(host, port)
                assertIndependentHealth()
                assertEquals(0L, controlRange(prefix + "owned/crud").count)

                if (restartable) {
                    relay = PrivateEtcdRelay(host, port)
                    proveRelayControl(checkNotNull(relay))
                }
                val endpoint = relay?.let { "127.0.0.1:${it.port}" } ?: "$host:$port"
                config = EtcdConfig().setEndPoint(EndPoint("private-etcd", listOf(endpoint)))
                    .setConfigNamespace(prefix)
                context.registerBean(CommonAnnotationBeanPostProcessor::class.java,
                    Supplier { CommonAnnotationBeanPostProcessor() })
                context.registerBean(EtcdClient::class.java, Supplier {
                    EtcdClient(config, CommonConfig()).also { owningClient ->
                        client = owningClient
                        watchExecutor = ReflectionTestUtils.getField(owningClient.watchManager,
                            "serializeExecutor") as ExecutorService
                    }
                })
                assertTimeoutPreemptively(COMMAND_DEADLINE, Executable { context.refresh() })
                assertFalse(checkNotNull(client).channel.isShutdown)
                assertFalse(checkNotNull(client).scheduler.isShutdown)
                log.info { "Actual EtcdClient/KVManager ready for $prefix" }
            } catch (failure: Throwable) {
                try {
                    close()
                } catch (cleanup: Throwable) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }

        fun key(suffix: String): String = (prefix + suffix).also { keys.add(it) }

        fun trackKey(key: String): String = key.also { keys.add(it) }

        fun trackWatch(watchId: Long): Long = watchId.also { watchIds.add(it) }

        fun forgetWatch(watchId: Long) { watchIds.remove(watchId) }

        fun beforeClientClose(action: Executable) { dependentCleanup.add(action) }

        fun responses(): CopyOnWriteArrayList<Rpc.WatchResponse> {
            val responses = CopyOnWriteArrayList<Rpc.WatchResponse>()
            subscriptions.add(owningClient.watchManager.eventSource.subscribe { responses.add(it) })
            return responses
        }

        fun connections(): CopyOnWriteArrayList<GrpcFluxStream.ConnectionEvent> {
            val events = CopyOnWriteArrayList<GrpcFluxStream.ConnectionEvent>()
            subscriptions.add(owningClient.watchManager.connectionEventSource.subscribe { events.add(it) })
            return events
        }

        suspend fun restartSameContainer() {
            withTimeout(20000) {
                val stableRelay = checkNotNull(relay) { "Only reconnect cases enable the private relay" }
                val id = container.containerId
                val relayPort = stableRelay.port
                val endpoint = config.endPoint.hosts.toList()
                val channel = owningClient.channel
                lateinit var startedAt: String
                assertTimeoutPreemptively(COMMAND_DEADLINE, Executable {
                    startedAt = checkNotNull(container.dockerClient.inspectContainerCmd(id).exec().state.startedAt)
                })
                val outageConnections = connections()
                stableRelay.assertHealthy()
                stableRelay.pause()
                awaitEtcdValue("real watch transport DISCONNECTED before backend restart", 3000) {
                    outageConnections.firstOrNull { it == GrpcFluxStream.ConnectionEvent.DISCONNECTED }
                }
                log.info { "Restarting private etcd $id behind unchanged loopback relay port $relayPort for $prefix" }
                assertTimeoutPreemptively(Duration.ofSeconds(10), Executable {
                    container.dockerClient.restartContainerCmd(id).withTimeout(1).exec()
                })
                assertTimeoutPreemptively(COMMAND_DEADLINE, Executable {
                    val inspected = container.dockerClient.inspectContainerCmd(id).exec()
                    assertEquals(id, inspected.id)
                    assertTrue(inspected.state.running == true)
                    assertTrue(startedAt != inspected.state.startedAt, "The actual private etcd process must restart")
                    val bindings = checkNotNull(inspected.networkSettings.ports.bindings[ExposedPort.tcp(2379)])
                    assertTrue(bindings.isNotEmpty())
                    backendPort = bindings.map { it.hostPortSpec.toInt() }.toSet().single()
                })
                val previousControl = controlChannel
                controlChannel = controlChannel(container.host, backendPort)
                previousControl?.let {
                    it.shutdownNow()
                    assertTrue(it.awaitTermination(2, TimeUnit.SECONDS))
                }
                var lastHealthFailure: Throwable? = null
                try {
                    awaitEtcdValue("independent health after restart", 9000) {
                        try {
                            assertIndependentHealth()
                            true
                        } catch (failure: Exception) {
                            lastHealthFailure = failure
                            null
                        } catch (failure: AssertionError) {
                            lastHealthFailure = failure
                            null
                        }
                    }
                } catch (failure: Throwable) {
                    lastHealthFailure?.let { failure.addSuppressed(it) }
                    throw failure
                }
                stableRelay.resume(container.host, backendPort)
                proveRelayControl(stableRelay)
                assertEquals(id, container.containerId)
                assertSame(stableRelay, relay)
                stableRelay.assertListening(relayPort)
                stableRelay.assertHealthy()
                assertSame(channel, owningClient.channel)
                assertEquals(endpoint, config.endPoint.hosts.toList())
                log.info { "Same private etcd process restarted at backend port $backendPort; owning relay endpoint unchanged for $prefix" }
            }
        }

        private fun controlChannel(host: String, port: Int): ManagedChannel =
            ManagedChannelBuilder.forAddress(host, port).usePlaintext().build().also { controlChannels.add(it) }

        private fun proveRelayControl(stableRelay: PrivateEtcdRelay) {
            stableRelay.assertListening(stableRelay.port)
            val probe = controlChannel("127.0.0.1", stableRelay.port)
            val status = MaintenanceGrpc.newBlockingStub(probe).withDeadlineAfter(2, TimeUnit.SECONDS)
                .status(Rpc.StatusRequest.getDefaultInstance())
            assertEquals(serverVersion, status.version)
            assertTrue(status.header.memberId != 0L)
            probe.shutdownNow()
            assertTrue(probe.awaitTermination(2, TimeUnit.SECONDS))
            stableRelay.assertHealthy()
        }

        private fun assertIndependentHealth() {
            val host = container.host
            val port = backendPort
            assertTimeoutPreemptively(COMMAND_DEADLINE, Executable {
                val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
                val request = HttpRequest.newBuilder(URI("http", null, host, port, "/health", null, null))
                    .timeout(Duration.ofSeconds(2)).GET().build()
                val health = http.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(200, health.statusCode())
                assertTrue(Regex("\"health\"\\s*:\\s*\"true\"").containsMatchIn(health.body()),
                    "Independent etcd health must report true: ${health.body()}")
                clusterVersion?.let { expectedProtocol ->
                    val versionRequest = HttpRequest.newBuilder(URI("http", null, host, port, "/version", null, null))
                        .timeout(Duration.ofSeconds(2)).GET().build()
                    val version = http.send(versionRequest, HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, version.statusCode())
                    assertTrue(Regex("\"etcdserver\"\\s*:\\s*\"${Regex.escape(serverVersion)}\"")
                        .containsMatchIn(version.body()), "Exact etcd server metadata: ${version.body()}")
                    assertTrue(Regex("\"etcdcluster\"\\s*:\\s*\"${Regex.escape(expectedProtocol)}\"")
                        .containsMatchIn(version.body()), "Exact etcd protocol metadata: ${version.body()}")
                }
            })
            val status = MaintenanceGrpc.newBlockingStub(checkNotNull(controlChannel))
                .withDeadlineAfter(2, TimeUnit.SECONDS).status(Rpc.StatusRequest.getDefaultInstance())
            assertEquals(serverVersion, status.version)
            assertTrue(status.header.memberId != 0L)
            assertTrue(status.header.revision > 0L)
            assertTrue(status.leader != 0L)
            assertEquals(0, status.errorsCount)
        }

        fun controlRange(key: String): Rpc.RangeResponse = KVGrpc.newBlockingStub(checkNotNull(controlChannel))
            .withDeadlineAfter(2, TimeUnit.SECONDS)
            .range(Rpc.RangeRequest.newBuilder().setKey(ByteString.copyFromUtf8(key)).build())

        override fun close() {
            log.info { "Cleaning exact etcd keys, owning context and private container for $prefix" }
            val cleanup = dependentCleanup.toMutableList()
            watchIds.forEach { id ->
                cleanup += Executable { runBlocking {
                    assertTrue(withTimeout(5000) { owningClient.watchManager.safeUnWatch(id) })
                } }
                cleanup += Executable {
                    owningClient.watchManager.deSubscribeEventSource(id)
                    assertFalse((ReflectionTestUtils.getField(owningClient.watchManager, "subscribers") as Map<*, *>).containsKey(id))
                    assertFalse((ReflectionTestUtils.getField(owningClient.watchManager, "watchCommands") as Map<*, *>).containsKey(id))
                }
            }
            subscriptions.forEach { subscription ->
                cleanup += Executable { subscription.dispose(); assertTrue(subscription.isDisposed) }
            }
            cleanup += keys.map { key -> Executable {
                log.info { "Deleting exact private etcd key $key" }
                val channel = checkNotNull(controlChannel)
                KVGrpc.newBlockingStub(channel).withDeadlineAfter(2, TimeUnit.SECONDS)
                    .deleteRange(Rpc.DeleteRangeRequest.newBuilder().setKey(ByteString.copyFromUtf8(key)).build())
                assertEquals(0L, controlRange(key).count, "Exact fixture key must be absent after cleanup")
            } }
            cleanup += Executable {
                assertTimeoutPreemptively(Duration.ofSeconds(12), Executable { context.close() })
            }
            cleanup += Executable { assertFalse(context.isActive) }
            cleanup += Executable { client?.let {
                assertTrue(it.channel.isShutdown, "Owning context must shut down the real client channel")
                assertTrue(it.channel.awaitTermination(2, TimeUnit.SECONDS))
            } }
            cleanup += Executable { client?.let {
                assertTrue(it.scheduler.isShutdown, "Owning context must shut down the keepalive scheduler")
                assertTrue(it.scheduler.awaitTermination(2, TimeUnit.SECONDS))
            } }
            cleanup += Executable { watchExecutor?.let {
                assertTrue(it.isShutdown, "Owning context must shut down the actual watch executor")
                assertTrue(it.awaitTermination(2, TimeUnit.SECONDS))
            } }
            // Fallback follows owning-lifecycle assertions so it cannot conceal a lifecycle failure.
            cleanup += Executable { client?.let {
                it.channel.shutdownNow()
                assertTrue(it.channel.awaitTermination(2, TimeUnit.SECONDS))
            } }
            cleanup += Executable { client?.let {
                it.scheduler.shutdownNow()
                assertTrue(it.scheduler.awaitTermination(2, TimeUnit.SECONDS))
            } }
            cleanup += Executable { watchExecutor?.let {
                it.shutdownNow()
                assertTrue(it.awaitTermination(2, TimeUnit.SECONDS))
            } }
            cleanup += Executable { relay?.close() }
            cleanup += Executable { relay?.forceClose() }
            controlChannels.forEach { control ->
                cleanup += Executable {
                    control.shutdownNow()
                    assertTrue(control.awaitTermination(2, TimeUnit.SECONDS))
                }
            }
            cleanup += Executable {
                assertTimeoutPreemptively(Duration.ofSeconds(15), Executable { container.stop() })
            }
            cleanup += Executable { assertFalse(container.isRunning, "Private etcd container must stop") }
            cleanup += Executable { network.close() }
            assertAll("attempt-all private etcd cleanup", cleanup.stream())
        }
    }

    companion object {
        private val log = KotlinLogging.logger {}
        private const val ETCD_IMAGE = "gcr.io/etcd-development/etcd:v3.6.5"
        private val COMMAND_DEADLINE = Duration.ofSeconds(5)

        private suspend fun <T : kotlin.Any> Mono<T>.awaitResult(): T =
            withTimeout(COMMAND_DEADLINE.toMillis()) { awaitSingle() }

        private suspend fun <T : kotlin.Any> Mono<T>.awaitOptional(): T? =
            withTimeout(COMMAND_DEADLINE.toMillis()) { awaitSingleOrNull() }
    }
}

private val etcdProbeLog = KotlinLogging.logger {}

internal suspend fun <T : kotlin.Any> Mono<T>.awaitEtcd(): T = withTimeout(5000) { awaitSingle() }

internal suspend fun <T : kotlin.Any> awaitEtcdValue(
    phase: String,
    timeoutMillis: Long = 5000,
    observe: () -> T?
): T {
    etcdProbeLog.info { "Awaiting etcd phase: $phase" }
    return withTimeout(timeoutMillis) {
        var value = observe()
        while (value == null) {
            delay(25)
            value = observe()
        }
        checkNotNull(value)
    }
}
