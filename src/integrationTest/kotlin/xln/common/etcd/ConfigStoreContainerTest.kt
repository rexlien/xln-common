package xln.common.etcd

import com.google.protobuf.Any
import com.google.protobuf.ByteString
import com.google.protobuf.StringValue
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mvccpb.Kv
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.function.Executable
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor
import org.springframework.context.support.GenericApplicationContext
import org.springframework.test.util.ReflectionTestUtils
import reactor.core.Disposable
import xln.common.Context
import xln.common.config.CommonConfig
import xln.common.grpc.GrpcFluxStream
import xln.common.proto.config.ConfigOuterClass.Config
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

@Timeout(value = 120, unit = TimeUnit.SECONDS)
class ConfigStoreContainerTest {
    private data class Observation(val watchId: Long, val phase: ConfigStore.WatchPhase, val events: List<Kv.Event>)

    @Test
    fun owningConfigStoreInitializesUpdatesDeletesAndReRegistersAfterReconnect() = runBlocking {
        EtcdServiceContainerTest.EtcdFixture(restartable = true).use { fixture ->
            val context = GenericApplicationContext()
            val meters = SimpleMeterRegistry()
            var store: ConfigStore? = null
            var executor: ExecutorService? = null
            val ownedSubscriptions = CopyOnWriteArrayList<Disposable>()
            fixture.beforeClientClose(Executable {
                store?.let {
                    val subscriptions = ReflectionTestUtils.getField(it, "subscribers") as Map<*, *>
                    ownedSubscriptions.addAll(subscriptions.values.map { value -> value as Disposable })
                }
            })
            fixture.beforeClientClose(Executable {
                assertTimeoutPreemptively(Duration.ofSeconds(10), Executable { context.close() })
            })
            fixture.beforeClientClose(Executable { assertFalse(context.isActive) })
            fixture.beforeClientClose(Executable { store?.let {
                assertTrue((ReflectionTestUtils.getField(it, "connectionEvents") as Disposable).isDisposed)
                assertTrue((ReflectionTestUtils.getField(it, "subscribers") as Map<*, *>).isEmpty())
                assertTrue(ownedSubscriptions.all { subscription -> subscription.isDisposed })
            } })
            fixture.beforeClientClose(Executable { executor?.let {
                assertTrue(it.isShutdown, "ConfigStore context must shut down its actual worker")
                assertTrue(it.awaitTermination(2, TimeUnit.SECONDS))
            } })
            fixture.beforeClientClose(Executable { executor?.let {
                it.shutdownNow()
                assertTrue(it.awaitTermination(2, TimeUnit.SECONDS))
            } })
            fixture.beforeClientClose(Executable { meters.close(); assertTrue(meters.isClosed) })
            context.registerBean(CommonAnnotationBeanPostProcessor::class.java,
                Supplier { CommonAnnotationBeanPostProcessor() })
            context.registerBean(ConfigStore::class.java, Supplier {
                ConfigStore(fixture.config, fixture.owningClient, Context(CommonConfig()), meters).also {
                    store = it
                    executor = ReflectionTestUtils.getField(it, "serializeExecutor") as ExecutorService
                }
            })
            assertTimeoutPreemptively(Duration.ofSeconds(5), Executable { context.refresh() })
            val owningStore = checkNotNull(store)
            val directory = "owned-${UUID.randomUUID()}"
            val siblingDirectory = "sibling-${UUID.randomUUID()}"
            val key = "value"
            val rawKey = fixture.trackKey("xln-config/${fixture.config.configNamespace}/$directory/$key")
            val siblingKey = fixture.trackKey("xln-config/${fixture.config.configNamespace}/$siblingDirectory/$key")
            fun config(value: String) = Config.newBuilder()
                .putProps("message", Any.pack(StringValue.of(value))).build()
            val initial = config("initial-測試")
            val updated = config("updated-${UUID.randomUUID()}")
            val persisted = config("persisted-${UUID.randomUUID()}")
            val fresh = config("fresh-${UUID.randomUUID()}")
            val sibling = config("isolated")
            withTimeout(5000) {
                owningStore.store(directory, key, initial)
                owningStore.store(siblingDirectory, key, sibling)
            }
            val observations = CopyOnWriteArrayList<Observation>()
            val responses = fixture.responses()
            val connections = fixture.connections()
            withTimeout(5000) {
                owningStore.registerWatch(directory) { watchId, phase, events ->
                    fixture.trackWatch(watchId)
                    observations.add(Observation(watchId, phase, events.toList()))
                }
            }
            val initialized = observations.single { it.phase == ConfigStore.WatchPhase.INIT }
            assertEquals(listOf(rawKey), initialized.events.map { it.kv.key.toStringUtf8() })
            assertEquals(initial.toByteString(), initialized.events.single().kv.value)
            assertEquals(Kv.Event.EventType.PUT, initialized.events.single().type)
            awaitEtcdValue("ConfigStore initial server watch created") {
                responses.firstOrNull { it.watchId == initialized.watchId && it.created }
            }
            assertEquals(initial, owningStore.getConfig(directory, key))
            assertEquals(1L, checkNotNull(owningStore.getConfigWithVersion(directory, key)).getVersion())
            assertEquals(setOf(key), owningStore.getConfigs(directory).keys)
            withTimeout(5000) { owningStore.store(directory, key, updated) }
            awaitEtcdValue("ConfigStore RUNNING exact update") {
                observations.firstOrNull { it.phase == ConfigStore.WatchPhase.RUNNING &&
                    it.events.any { event -> event.kv.key.toStringUtf8() == rawKey &&
                        event.type == Kv.Event.EventType.PUT && event.kv.value == updated.toByteString() } }
            }
            awaitEtcdValue("ConfigStore cache updated after callback") {
                owningStore.getConfigWithVersion(directory, key)?.takeIf {
                    it.value == updated && it.getVersion() == 2L }
            }
            assertEquals(updated.toByteString(), fixture.controlRange(rawKey).getKvs(0).value)
            fixture.kv.delete(rawKey).awaitEtcd()
            awaitEtcdValue("ConfigStore RUNNING exact deletion") {
                observations.firstOrNull { it.phase == ConfigStore.WatchPhase.RUNNING &&
                    it.events.any { event -> event.type == Kv.Event.EventType.DELETE &&
                        event.kv.key.toStringUtf8() == rawKey } }
            }
            awaitEtcdValue("ConfigStore deleted cache entry") {
                true.takeIf { owningStore.getConfig(directory, key) == null && owningStore.getConfigs(directory).isEmpty() }
            }
            assertNull(owningStore.getConfigWithVersion(directory, key))
            withTimeout(5000) { owningStore.store(directory, key, persisted) }
            awaitEtcdValue("ConfigStore persisted cache value before restart") {
                owningStore.getConfig(directory, key)?.takeIf { it == persisted }
            }
            val observationMarker = observations.size
            val connectionMarker = connections.size
            withTimeout(20000) {
                fixture.restartSameContainer()
                awaitEtcdValue("ConfigStore actual disconnect then reconnect", 10000) {
                    val currentConnections = connections.drop(connectionMarker)
                    val disconnected = currentConnections.indexOf(GrpcFluxStream.ConnectionEvent.DISCONNECTED)
                    true.takeIf { disconnected >= 0 &&
                        currentConnections.indexOf(GrpcFluxStream.ConnectionEvent.RE_CONNECTED) > disconnected }
                }
                val reinitialized = awaitEtcdValue("ConfigStore registered directory reinitializes", 10000) {
                    observations.drop(observationMarker).firstOrNull { it.phase == ConfigStore.WatchPhase.INIT &&
                        it.events.any { event -> event.kv.value == persisted.toByteString() } }
                }
                assertTrue(reinitialized.watchId != initialized.watchId)
                assertEquals(listOf(rawKey), reinitialized.events.map { it.kv.key.toStringUtf8() })
                awaitEtcdValue("ConfigStore re-registered server watch created", 10000) {
                    responses.firstOrNull { it.watchId == reinitialized.watchId && it.created }
                }
            }
            withTimeout(5000) { owningStore.store(directory, key, fresh) }
            awaitEtcdValue("ConfigStore RUNNING fresh nonce after re-registration") {
                observations.drop(observationMarker).firstOrNull { it.phase == ConfigStore.WatchPhase.RUNNING &&
                    it.events.any { event -> event.type == Kv.Event.EventType.PUT &&
                        event.kv.key.toStringUtf8() == rawKey && event.kv.value == fresh.toByteString() } }
            }
            val finalVersion = awaitEtcdValue("ConfigStore fresh value after reconnect") {
                owningStore.getConfigWithVersion(directory, key)?.takeIf { it.value == fresh && it.getVersion() == 2L }
            }
            val raw = fixture.controlRange(rawKey).getKvs(0)
            assertEquals(fresh.toByteString(), raw.value)
            assertEquals(raw.modRevision, finalVersion.getModRevision())
            assertEquals(raw.createRevision, finalVersion.getCreateRevision())
            assertEquals(sibling.toByteString(), fixture.controlRange(siblingKey).getKvs(0).value)
            assertTrue(observations.flatMap { it.events }.all { it.kv.key == ByteString.copyFromUtf8(rawKey) })
        }
    }
}
