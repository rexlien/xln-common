package xln.common.etcd

import com.google.protobuf.ByteString
import com.google.protobuf.BytesValue
import etcdserverpb.KVGrpc
import etcdserverpb.LeaseGrpc
import etcdserverpb.Rpc
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mvccpb.Kv
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.function.Executable
import org.springframework.test.util.ReflectionTestUtils
import xln.common.grpc.GrpcFluxStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Explicit isolated baseline, not proof that configured beta endpoints form this topology.
 * gcr.io/etcd-development/etcd:v3.4.3 manifest/config checked 2026-11-03: this digest is
 * linux/amd64, created 2019-10-23, with /usr/local/bin/etcd. An amd64 Docker daemon or
 * separately validated linux/amd64 emulation is required; startup failures are never skips.
 * This suite asserts running gRPC server 3.4.3 and HTTP cluster protocol 3.4.0 before workflows.
 * Single-member restart covers transport recovery; multi-member endpoint/leader failure stays open.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Etcd343CompatibilityContainerTest {

    @Test
    fun owningKvManagerPreservesBinaryCrudCasAndProtobufOnEtcd343() = runBlocking {
        fixture().use { fixture ->
            val key = fixture.key("owned/cas")
            val protobufKey = fixture.key("owned/protobuf")
            val sibling = fixture.key("sibling/value")
            val original = ByteString.copyFromUtf8("原始值 café \u0000")
            val replacement = ByteString.copyFromUtf8("更新值 ✓")
            assertEquals(0L, fixture.kv.getRaw(key).awaitEtcd().count)
            fixture.kv.put(sibling, "separate").awaitEtcd()
            assertTrue(fixture.kv.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                .withKey(key).withValue(original)).putIfAbsent()).awaitEtcd().succeeded)
            val created = fixture.kv.getRaw(key).awaitEtcd().getKvs(0)
            assertEquals(original, created.value)
            assertEquals(1L, created.version)
            assertFalse(fixture.kv.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                .withKey(key).withValue(replacement)).putIfAbsent()).awaitEtcd().succeeded)
            assertFalse(fixture.kv.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                .withKey(key).withValue(replacement)).putIfSameVersion(2)).awaitEtcd().succeeded)
            assertEquals(created, fixture.controlRange(key).getKvs(0))
            assertTrue(fixture.kv.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                .withKey(key).withValue(replacement)).putIfSameVersion(created.version)).awaitEtcd().succeeded)
            val updated = fixture.controlRange(key).getKvs(0)
            assertEquals(replacement, fixture.kv.get(key).awaitEtcd())
            assertEquals(2L, updated.version)
            assertEquals(created.createRevision, updated.createRevision)
            assertTrue(updated.modRevision > created.modRevision)
            val message = BytesValue.of(ByteString.copyFrom(byteArrayOf(0, 1, -1, 65)))
            fixture.kv.putMessage(protobufKey, message).awaitEtcd()
            assertEquals(message, fixture.kv.getMessage(protobufKey, BytesValue::class.java).awaitEtcd())
            assertEquals(message.toByteString(), fixture.controlRange(protobufKey).getKvs(0).value)
            assertFalse(fixture.kv.transactDelete(key, KVManager.TransactDelete()
                .enableCompareVersion(created.version)).awaitEtcd().succeeded)
            assertTrue(fixture.kv.transactDelete(key, KVManager.TransactDelete()
                .enableCompareCreateRevision(updated.createRevision)
                .enableCompareVersion(updated.version)).awaitEtcd().succeeded)
            assertEquals(0L, fixture.kv.getRaw(key).awaitEtcd().count)
            assertEquals(1L, fixture.kv.delete(protobufKey).awaitEtcd().deleted)
            assertEquals(ByteString.copyFromUtf8("separate"), fixture.controlRange(sibling).getKvs(0).value)
        }
    }

    @Test
    fun compactedWatchReportsCancellationAndSafeWatchResumesAfterSameContainerRestart() = runBlocking {
        fixture(restartable = true).use { fixture ->
            val key = fixture.key("safe/value")
            val sibling = fixture.key("separate/value")
            val original = ByteString.copyFromUtf8("snapshot-${UUID.randomUUID()}")
            val newer = ByteString.copyFromUtf8("before-restart-${UUID.randomUUID()}")
            val fresh = ByteString.copyFromUtf8("after-restart-${UUID.randomUUID()}")
            val historical = fixture.kv.put(key, original).awaitEtcd()
            val compacted = fixture.kv.put(sibling, "isolated").awaitEtcd()
            // Compaction has no KVManager wrapper; use the owning custom client's generated RPC/channel.
            KVGrpc.newBlockingStub(fixture.owningClient.channel).withDeadlineAfter(2, TimeUnit.SECONDS)
                .compact(Rpc.CompactionRequest.newBuilder().setRevision(compacted.header.revision)
                    .setPhysical(true).build())
            val compactResponses = fixture.responses()
            val historicalWatch = fixture.trackWatch(fixture.owningClient.watchManager.safeStartWatch(
                WatchManager.WatchOptions(key).withStartRevision(historical.header.revision)).awaitEtcd())
            val cancelled = awaitEtcdValue("3.4.3 compacted history is explicitly cancelled") {
                compactResponses.firstOrNull { it.watchId == historicalWatch && it.canceled }
            }
            assertEquals(compacted.header.revision, cancelled.compactRevision)
            assertTrue(cancelled.eventsList.isEmpty(), "Compacted history must never be fabricated")
            assertTrue(fixture.owningClient.watchManager.safeStopWatch(historicalWatch).awaitEtcd())
            fixture.forgetWatch(historicalWatch)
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

    @Test
    fun owningLeaseManagerKeepsAliveExpiresAndObservesRevocationOnEtcd343(): Unit = runBlocking {
        fixture().use { fixture ->
            val manager = fixture.owningClient.leaseManager
            val events = CopyOnWriteArrayList<LeaseManager.LeaseEvent>()
            val subscription = manager.eventSource.subscribe { events.add(it) }
            fixture.beforeClientClose(Executable {
                subscription.dispose()
                assertTrue(subscription.isDisposed)
            })
            val key = fixture.key("lease/kept")
            val grantedAt = System.nanoTime()
            val kept = manager.createOrGetLease(0, 3, true, 500).awaitEtcd()
            assertTrue(kept.leaseID != 0L)
            assertEquals(3L, kept.response.getTTL())
            assertEquals("", kept.response.error)
            val payload = ByteString.copyFromUtf8("leased-${UUID.randomUUID()}")
            fixture.kv.put(KVManager.PutOptions().withKey(key).withValue(payload)
                .withLeaseID(kept.leaseID)).awaitEtcd()
            val originalExpiry = kept.ttlTime
            awaitEtcdValue("3.4.3 owning keepalive extends the original server lease", 10000) {
                true.takeIf { System.nanoTime() - grantedAt >= TimeUnit.SECONDS.toNanos(kept.response.getTTL() + 1) &&
                    kept.ttlTime > originalExpiry }
            }
            val retained = fixture.controlRange(key).getKvs(0)
            assertEquals(payload, retained.value)
            assertEquals(kept.leaseID, retained.lease)
            assertTrue(leaseStatus(fixture, kept.leaseID).getTTL() > 0L,
                "A server TTL after the original expiry independently proves keepalive")
            assertTrue(events.any { it.type == LeaseManager.LeaseEvent.Type.ADDED && it.info.leaseID == kept.leaseID })

            kept.setKeepAlive(false)
            awaitEtcdValue("3.4.3 server expiry removes the exact leased key", 10000) {
                true.takeIf { fixture.controlRange(key).count == 0L }
            }
            assertEquals(-1L, leaseStatus(fixture, kept.leaseID).getTTL())
            awaitEtcdValue("owning manager observes expired lease removal") {
                true.takeIf { manager.getLease(kept.leaseID) == null && kept.isDeleted &&
                    events.count { it.type == LeaseManager.LeaseEvent.Type.REMOVED && it.info.leaseID == kept.leaseID } == 1 }
            }

            val revokedKey = fixture.key("lease/revoked")
            val revoked = manager.createOrGetLease(0, 10, true, 500).awaitEtcd()
            fixture.kv.put(KVManager.PutOptions().withKey(revokedKey).withValue(payload)
                .withLeaseID(revoked.leaseID)).awaitEtcd()
            assertEquals(revoked.leaseID, fixture.controlRange(revokedKey).getKvs(0).lease)
            // LeaseManager exposes grant/keepalive only; revocation uses the owning client's generated RPC/channel.
            LeaseGrpc.newBlockingStub(fixture.owningClient.channel).withDeadlineAfter(2, TimeUnit.SECONDS)
                .leaseRevoke(Rpc.LeaseRevokeRequest.newBuilder().setID(revoked.leaseID).build())
            assertEquals(0L, fixture.controlRange(revokedKey).count)
            assertEquals(-1L, leaseStatus(fixture, revoked.leaseID).getTTL())
            awaitEtcdValue("owning manager observes server-revoked lease removal", 10000) {
                true.takeIf { manager.getLease(revoked.leaseID) == null && revoked.isDeleted &&
                    events.count { it.type == LeaseManager.LeaseEvent.Type.REMOVED && it.info.leaseID == revoked.leaseID } == 1 }
            }
        }
        Unit
    }

    private fun leaseStatus(fixture: EtcdServiceContainerTest.EtcdFixture, id: Long): Rpc.LeaseTimeToLiveResponse =
        LeaseGrpc.newBlockingStub(fixture.owningClient.channel).withDeadlineAfter(2, TimeUnit.SECONDS)
            .leaseTimeToLive(Rpc.LeaseTimeToLiveRequest.newBuilder().setID(id).setKeys(true).build())

    private fun fixture(restartable: Boolean = false) = EtcdServiceContainerTest.EtcdFixture(
        restartable = restartable,
        image = "gcr.io/etcd-development/etcd@sha256:3894798fdcc68d408401917bafb6bc98abf557bd474aabf0316f1e0722467a63",
        serverVersion = "3.4.3",
        clusterVersion = "3.4.0",
        platform = "linux/amd64"
    )
}
