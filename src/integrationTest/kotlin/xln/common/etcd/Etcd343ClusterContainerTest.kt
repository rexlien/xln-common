package xln.common.etcd

import com.google.protobuf.ByteString
import etcdserverpb.ClusterGrpc
import etcdserverpb.KVGrpc
import etcdserverpb.LeaseGrpc
import etcdserverpb.MaintenanceGrpc
import etcdserverpb.Rpc
import io.github.oshai.kotlinlogging.KotlinLogging
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Status
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.delay
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mvccpb.Kv
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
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
import reactor.core.Disposable
import reactor.core.publisher.Mono
import xln.common.config.CommonConfig
import xln.common.config.EtcdConfig
import xln.common.grpc.GrpcFluxStream
import xln.common.proxy.EndPoint
import xln.common.service.EtcdClient
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/**
 * Representative isolated 3.4.3 quorum, not an inventory of beta membership or support certification.
 * The exact image is amd64-only; an amd64 daemon or validated emulation is required.
 * The real resolver groups all endpoints into one EquivalentAddressGroup. These tests establish
 * observed endpoint failover with round_robin configured, not balanced traffic across members.
 */
@Timeout(value = 150, unit = TimeUnit.SECONDS)
class Etcd343ClusterContainerTest {

    @Test
    fun sameOwningClientRecoversAfterContactedEndpointLoss(): Unit = runBlocking {
        ClusterFixture().use { fixture ->
            val owner = fixture.owningClient
            val channel = owner.channel
            val endpoints = fixture.config.endPoint.hosts.toList()
            val key = fixture.key("endpoint/value")
            val original = nonce("before-endpoint-loss")
            val replacement = nonce("after-endpoint-loss")
            owner.kvManager.put(key, original).clusterAwait()
            val before = owner.kvManager.getRaw(key).clusterAwait()
            assertEquals(original, before.getKvs(0).value)
            val contacted = fixture.member(before.header.memberId)
            log.info { "Observed owning Range serving member ${contacted.name}/${contacted.id}; losing that endpoint" }
            fixture.kill(contacted)
            val survivors = fixture.awaitQuorum(expectedSize = 2)
            assertFalse(survivors.contains(contacted.id))

            val recovered = eventually("same owning KV reaches a surviving member") {
                owner.kvManager.getRaw(key).clusterAwait().takeIf { it.header.memberId in survivors }
            }
            assertEquals(original, recovered.getKvs(0).value)
            assertNotEquals(contacted.id, recovered.header.memberId)
            val changed = owner.kvManager.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                .withKey(key).withValue(replacement)).putIfSameVersion(before.getKvs(0).version)).clusterAwait()
            assertTrue(changed.succeeded)
            assertTrue(changed.header.memberId in survivors)
            assertFalse(owner.kvManager.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                .withKey(key).withValue(nonce("stale-cas")))
                .putIfSameVersion(before.getKvs(0).version)).clusterAwait().succeeded)
            val after = owner.kvManager.getRaw(key).clusterAwait()
            assertEquals(replacement, after.getKvs(0).value)
            assertEquals(before.getKvs(0).version + 1, after.getKvs(0).version)
            assertEquals(before.getKvs(0).createRevision, after.getKvs(0).createRevision)
            assertTrue(after.header.revision > before.header.revision)
            fixture.liveMembers().forEach { member ->
                assertEquals(replacement, fixture.range(member, key).getKvs(0).value,
                    "Both surviving members must independently serve the committed replacement")
            }
            val progressKey = fixture.key("endpoint/further-progress")
            val progress = owner.kvManager.put(progressKey, nonce("further-progress")).clusterAwait()
            assertTrue(progress.header.revision > changed.header.revision)
            assertEquals(1L, owner.kvManager.getRaw(progressKey).clusterAwait().count)
            assertSame(owner, fixture.owningClient)
            assertSame(channel, fixture.owningClient.channel)
            assertEquals(endpoints, fixture.config.endPoint.hosts.toList())
        }
        Unit
    }

    @Test
    fun owningWatchAndLeaseSurviveLeaderLossWithQuorum(): Unit = runBlocking {
        ClusterFixture().use { fixture ->
            val owner = fixture.owningClient
            val channel = owner.channel
            val endpoints = fixture.config.endPoint.hosts.toList()
            val key = fixture.key("watch/value")
            val leaseKey = fixture.key("lease/kept")
            val original = nonce("snapshot")
            val beforeLoss = nonce("before-leader-loss")
            val probe = nonce("after-election-barrier")
            val fresh = nonce("fresh-after-leader-loss")
            val leased = nonce("keepalive-data")
            owner.kvManager.put(key, original).clusterAwait()
            val lease = owner.leaseManager.createOrGetLease(0, 5, true, 500).clusterAwait()
            fixture.leases.add(lease.leaseID)
            assertEquals(5L, lease.response.getTTL())
            assertTrue(lease.leaseID != 0L)
            owner.kvManager.put(KVManager.PutOptions().withKey(leaseKey).withValue(leased)
                .withLeaseID(lease.leaseID)).clusterAwait()
            val leaseExpiryBeforeLoss = lease.ttlTime

            val responses = CopyOnWriteArrayList<Rpc.WatchResponse>()
            val delivered = CopyOnWriteArrayList<Rpc.WatchResponse>()
            val snapshots = CopyOnWriteArrayList<Rpc.RangeResponse>()
            val connections = CopyOnWriteArrayList<GrpcFluxStream.ConnectionEvent>()
            val disconnected = CopyOnWriteArrayList<Boolean>()
            fixture.subscribe(owner.watchManager.eventSource.subscribe { responses.add(it) })
            fixture.subscribe(owner.watchManager.connectionEventSource.subscribe { connections.add(it) })
            val watch = withTimeout(5000) {
                owner.watchManager.safeWatch(fixture.prefix + "watch/", true, true, true,
                    { snapshots.add(it) }, { delivered.add(it) }, { disconnected.add(true) }, true)
            }
            fixture.watches.add(watch.watchID)
            assertEquals(1, snapshots.size)
            assertEquals(key, snapshots[0].getKvs(0).key.toStringUtf8())
            assertEquals(original, snapshots[0].getKvs(0).value)
            assertEquals(snapshots[0].header.revision + 1, watch.revisionToWatch)
            val created = eventually("owning watch server-created acknowledgement") {
                responses.firstOrNull { it.watchId == watch.watchID && it.created }
            }
            val watchMember = fixture.member(created.header.memberId)
            val beforePut = owner.kvManager.put(key, beforeLoss).clusterAwait()
            val beforeEvent = eventually("owning watch event before leader failure") {
                delivered.flatMap { it.eventsList }.firstOrNull { it.kv.value == beforeLoss }
            }
            assertEquals(beforePut.header.revision, beforeEvent.kv.modRevision)
            assertEquals(original, beforeEvent.prevKv.value)

            val initialLeader = fixture.leader()
            val responseMarker = responses.size
            val snapshotMarker = snapshots.size
            val connectionMarker = connections.size
            val disconnectMarker = disconnected.size
            log.info { "Losing actual leader ${initialLeader.name}/${initialLeader.id}; watch served by ${watchMember.id}" }
            fixture.kill(initialLeader)
            val failedAt = System.nanoTime()
            val survivors = fixture.awaitQuorum(expectedSize = 2, previousLeader = initialLeader.id)
            val newLeader = fixture.leader()
            assertNotEquals(initialLeader.id, newLeader.id)
            assertTrue(newLeader.id in survivors)
            assertFalse(survivors.contains(initialLeader.id))

            // This nonce is a readiness barrier: either the old stream delivers it, or a real
            // recreated safe watch snapshots it. A later distinct nonce must arrive as an event.
            eventually("same owning KV accepts a post-election write") {
                owner.kvManager.put(key, probe).clusterAwait()
            }
            eventually("watch makes progress after leader election") {
                true.takeIf {
                    delivered.flatMap { it.eventsList }.any { it.kv.value == probe } ||
                        snapshots.drop(snapshotMarker).any { response ->
                            response.kvsList.any { it.key.toStringUtf8() == key && it.value == probe }
                        }
                }
            }
            val lostWatchTransport = initialLeader.id == watchMember.id ||
                connections.drop(connectionMarker).contains(GrpcFluxStream.ConnectionEvent.DISCONNECTED) ||
                disconnected.size > disconnectMarker
            if (lostWatchTransport) {
                eventually("actual watch disconnect/reconnect, fresh snapshot and server recreation") {
                    val current = connections.drop(connectionMarker)
                    val disconnectIndex = current.indexOf(GrpcFluxStream.ConnectionEvent.DISCONNECTED)
                    val reconnectIndex = current.indexOf(GrpcFluxStream.ConnectionEvent.RE_CONNECTED)
                    true.takeIf {
                        disconnectIndex >= 0 && reconnectIndex > disconnectIndex &&
                            disconnected.size > disconnectMarker &&
                            snapshots.drop(snapshotMarker).any { response ->
                                response.kvsList.any { it.key.toStringUtf8() == key &&
                                    (it.value == beforeLoss || it.value == probe) }
                            } && responses.drop(responseMarker).any {
                                it.watchId == watch.watchID && it.created && it.header.memberId in survivors
                            }
                    }
                }
            } else {
                log.info { "Watch on surviving member ${watchMember.id} delivered after election; no disconnect claimed" }
            }
            val freshPut = owner.kvManager.put(key, fresh).clusterAwait()
            val freshResponse = eventually("fresh owning watch nonce after quorum and stream readiness") {
                delivered.firstOrNull { response -> response.eventsList.any { it.kv.value == fresh } }
            }
            val event = freshResponse.eventsList.single { it.kv.value == fresh }
            assertEquals(Kv.Event.EventType.PUT, event.type)
            assertEquals(key, event.kv.key.toStringUtf8())
            assertEquals(freshPut.header.revision, event.kv.modRevision)
            assertEquals(probe, event.prevKv.value)
            assertTrue(freshResponse.header.memberId in survivors)
            if (!lostWatchTransport) {
                assertEquals(watchMember.id, freshResponse.header.memberId,
                    "Without an observed reconnection, the fresh event must come from the surviving original stream")
            }
            val latest = owner.kvManager.getRaw(key).clusterAwait().getKvs(0)
            val finalValue = nonce("cas-after-election")
            assertTrue(owner.kvManager.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                .withKey(key).withValue(finalValue)).putIfSameVersion(latest.version)).clusterAwait().succeeded)
            assertFalse(owner.kvManager.transactPut(KVManager.TransactPut(KVManager.PutOptions()
                .withKey(key).withValue(nonce("stale-after-election")))
                .putIfSameVersion(latest.version)).clusterAwait().succeeded)

            // Wait beyond the failure-time TTL, so original grant/promotion grace alone cannot
            // establish this result. The server TTL and unchanged lease/key are independent controls.
            eventually("same keepalive lease survives beyond its failure-time TTL", 15000) {
                if (System.nanoTime() - failedAt < TimeUnit.SECONDS.toNanos(lease.response.getTTL() + 2)) {
                    null
                } else {
                    val retained = fixture.range(fixture.liveMembers().first(), leaseKey)
                    val ttl = fixture.leaseStatus(lease.leaseID)
                    true.takeIf { retained.count == 1L && retained.getKvs(0).value == leased &&
                        retained.getKvs(0).lease == lease.leaseID && ttl.getTTL() > 0 &&
                        lease.ttlTime > leaseExpiryBeforeLoss && !lease.isDeleted }
                }
            }
            assertSame(lease, owner.leaseManager.getLease(lease.leaseID))
            fixture.liveMembers().forEach { member ->
                assertEquals(finalValue, fixture.range(member, key).getKvs(0).value)
                assertEquals(leased, fixture.range(member, leaseKey).getKvs(0).value)
            }
            assertSame(owner, fixture.owningClient)
            assertSame(channel, fixture.owningClient.channel)
            assertEquals(endpoints, fixture.config.endPoint.hosts.toList())
        }
        Unit
    }

    private class PrivateEtcd : GenericContainer<PrivateEtcd>(DockerImageName.parse(IMAGE))

    private class Member(val name: String, val container: PrivateEtcd) {
        var channel: ManagedChannel? = null
        var id: Long = 0
        var failed = false
    }

    private class ClusterFixture : AutoCloseable {
        private val token = UUID.randomUUID().toString().replace("-", "")
        val prefix = "etcd343-cluster:$token/"
        private val network = Network.newNetwork()
        private val context = GenericApplicationContext()
        private val startup = Executors.newFixedThreadPool(3)
        private val progress = Executors.newSingleThreadScheduledExecutor()
        private val members = (0..2).map { Member("etcd343-${token.take(12)}-$it", PrivateEtcd()) }
        private val keys = linkedSetOf<String>()
        private val subscriptions = mutableListOf<Disposable>()
        val watches = linkedSetOf<Long>()
        val leases = linkedSetOf<Long>()
        private var client: EtcdClient? = null
        private var watchExecutor: ExecutorService? = null
        lateinit var config: EtcdConfig
            private set
        val owningClient: EtcdClient get() = checkNotNull(client)

        init {
            progress.scheduleAtFixedRate({ log.info { "Private etcd343 quorum workflow in progress for $prefix" } },
                5, 5, TimeUnit.SECONDS)
            try {
                val peers = members.joinToString(",") { "${it.name}=http://${it.name}:2380" }
                members.forEach { member ->
                    log.info { "Private etcd member ${member.name}: hostname=${member.name}, platform=linux/amd64" }
                    member.container.apply {
                        withNetwork(this@ClusterFixture.network)
                        withNetworkAliases(member.name)
                        withCreateContainerCmdModifier {
                            it.withPlatform("linux/amd64")
                            it.withHostName(member.name)
                        }
                        withExposedPorts(2379)
                        withReuse(false)
                        withCommand("/usr/local/bin/etcd", "--name=${member.name}", "--data-dir=/etcd-data",
                            "--listen-client-urls=http://0.0.0.0:2379",
                            "--advertise-client-urls=http://${member.name}:2379",
                            "--listen-peer-urls=http://0.0.0.0:2380",
                            "--initial-advertise-peer-urls=http://${member.name}:2380",
                            "--initial-cluster=$peers", "--initial-cluster-token=$token",
                            "--initial-cluster-state=new")
                        waitingFor(Wait.forHttp("/health").forPort(2379).forStatusCode(200))
                        withStartupTimeout(Duration.ofSeconds(35))
                    }
                }
                log.info { "Starting all three exact etcd3.4.3 members concurrently on a private network" }
                val tasks = members.map { member -> Callable { member.container.start() } }
                val futures = startup.invokeAll(tasks, 60, TimeUnit.SECONDS)
                futures.forEach { future ->
                    assertFalse(future.isCancelled, "Concurrent etcd cluster startup exceeded its 60 second deadline")
                    future.get()
                }
                startup.shutdown()
                assertTrue(startup.awaitTermination(2, TimeUnit.SECONDS))
                members.forEach { member ->
                    assertPrivateNetwork(member)
                    member.channel = ManagedChannelBuilder.forAddress(member.container.host,
                        member.container.getMappedPort(2379)).usePlaintext().build()
                    val status = status(member)
                    assertEquals("3.4.3", status.version)
                    assertTrue(status.header.memberId != 0L)
                    member.id = status.header.memberId
                    assertVersionMetadata(member)
                }
                assertEquals(3, members.map { it.id }.toSet().size)
                runBlocking { awaitQuorum(3) }
                members.forEach { member ->
                    val inventory = ClusterGrpc.newBlockingStub(control(member)).withDeadlineAfter(2, TimeUnit.SECONDS)
                        .memberList(Rpc.MemberListRequest.getDefaultInstance())
                    assertEquals(members.map { it.id }.toSet(), inventory.membersList.map { it.getID() }.toSet())
                    assertEquals(members.map { it.name }.toSet(), inventory.membersList.map { it.name }.toSet())
                    assertTrue(inventory.membersList.none { it.isLearner })
                    inventory.membersList.forEach { listed ->
                        assertEquals(listOf("http://${listed.name}:2380"), listed.peerURLsList)
                        assertEquals(listOf("http://${listed.name}:2379"), listed.clientURLsList)
                    }
                }
                val endpoints = members.map { "${it.container.host}:${it.container.getMappedPort(2379)}" }
                config = EtcdConfig().setEndPoint(EndPoint("private-etcd343-quorum", endpoints))
                    .setConfigNamespace(prefix)
                context.registerBean(CommonAnnotationBeanPostProcessor::class.java,
                    Supplier { CommonAnnotationBeanPostProcessor() })
                context.registerBean(EtcdClient::class.java, Supplier {
                    EtcdClient(config, CommonConfig()).also {
                        client = it
                        watchExecutor = ReflectionTestUtils.getField(it.watchManager, "serializeExecutor") as ExecutorService
                    }
                })
                assertTimeoutPreemptively(Duration.ofSeconds(5), Executable { context.refresh() })
                log.info { "Exact etcd3.4.3 cluster ready: members=${members.map { it.id }}, leader=${leader().id}" }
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
        fun subscribe(subscription: Disposable) { subscriptions.add(subscription) }
        fun liveMembers(): List<Member> = members.filterNot { it.failed }
        fun member(id: Long): Member = members.single { it.id == id }
        private fun control(member: Member): ManagedChannel = checkNotNull(member.channel)

        private fun status(member: Member): Rpc.StatusResponse = MaintenanceGrpc.newBlockingStub(control(member))
            .withDeadlineAfter(2, TimeUnit.SECONDS).status(Rpc.StatusRequest.getDefaultInstance())

        fun leader(): Member {
            val states = liveMembers().map { status(it) }
            val leaderId = states.map { it.leader }.toSet().single()
            assertTrue(leaderId != 0L)
            return member(leaderId)
        }

        suspend fun awaitQuorum(expectedSize: Int, previousLeader: Long? = null): Set<Long> =
            eventually("$expectedSize independent exact-version members agree on a live leader and linearizable reads") {
                val live = liveMembers()
                assertEquals(expectedSize, live.size)
                val states = live.map { status(it) }
                states.forEach { assertEquals("3.4.3", it.version) }
                val ids = states.map { it.header.memberId }.toSet()
                val leaders = states.map { it.leader }.toSet()
                val agreed = leaders.singleOrNull()
                if (ids.size != expectedSize || agreed == null || agreed !in ids || agreed == previousLeader ||
                    states.any { it.errorsCount != 0 || it.header.clusterId != states[0].header.clusterId }) {
                    null
                } else {
                    live.forEach { member ->
                        val read = range(member, prefix + "quorum-readiness")
                        assertEquals(0L, read.count)
                        assertEquals(member.id, read.header.memberId)
                    }
                    log.info { "Verified etcd quorum: live member IDs=$ids, leader=$agreed" }
                    ids
                }
            }

        fun kill(member: Member) {
            assertFalse(member.failed)
            assertTimeoutPreemptively(Duration.ofSeconds(5), Executable {
                member.container.dockerClient.killContainerCmd(member.container.containerId).exec()
            })
            member.failed = true
            assertTimeoutPreemptively(Duration.ofSeconds(5), Executable {
                assertFalse(member.container.isRunning, "The actually observed endpoint/leader must be stopped")
            })
        }

        fun range(member: Member, key: String): Rpc.RangeResponse = KVGrpc.newBlockingStub(control(member))
            .withDeadlineAfter(2, TimeUnit.SECONDS)
            .range(Rpc.RangeRequest.newBuilder().setKey(ByteString.copyFromUtf8(key)).build())

        fun leaseStatus(id: Long): Rpc.LeaseTimeToLiveResponse =
            LeaseGrpc.newBlockingStub(control(liveMembers().first())).withDeadlineAfter(2, TimeUnit.SECONDS)
                .leaseTimeToLive(Rpc.LeaseTimeToLiveRequest.newBuilder().setID(id).setKeys(true).build())

        private fun assertPrivateNetwork(member: Member) {
            assertTimeoutPreemptively(Duration.ofSeconds(5), Executable {
                val inspected = member.container.dockerClient
                    .inspectContainerCmd(member.container.containerId).exec()
                val expectedNetworkId = network.id
                assertEquals(expectedNetworkId, checkNotNull(inspected.hostConfig).networkMode,
                    "The actual member must use the fixture's requested private network")
                val attached = checkNotNull(inspected.networkSettings).networks.values
                    .single { it.networkID == expectedNetworkId }
                assertEquals(expectedNetworkId, attached.networkID)
                assertTrue(checkNotNull(attached.aliases).contains(member.name),
                    "The private network must publish the exact member peer alias")
                assertFalse(attached.ipAddress.isNullOrBlank(),
                    "Docker must assign this member an address on the actual private network")
                log.info { "Verified private etcd member ${member.name}: network=$expectedNetworkId, address=${attached.ipAddress}, alias=${member.name}" }
            })
        }

        private fun assertVersionMetadata(member: Member) {
            val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
            val request = HttpRequest.newBuilder(URI("http", null, member.container.host,
                member.container.getMappedPort(2379), "/version", null, null))
                .timeout(Duration.ofSeconds(2)).GET().build()
            val version = http.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, version.statusCode())
            assertTrue(Regex("\"etcdserver\"\\s*:\\s*\"3\\.4\\.3\"").containsMatchIn(version.body()))
            assertTrue(Regex("\"etcdcluster\"\\s*:\\s*\"3\\.4\\.0\"").containsMatchIn(version.body()))
        }

        override fun close() {
            progress.shutdownNow()
            log.info { "Closing owning client and every private etcd343 member for $prefix" }
            val cleanup = mutableListOf<Executable>()
            cleanup += Executable { assertTrue(progress.awaitTermination(2, TimeUnit.SECONDS)) }
            cleanup += Executable {
                startup.shutdownNow()
                assertTrue(startup.awaitTermination(5, TimeUnit.SECONDS), "All startup tasks must terminate before cleanup")
            }
            watches.forEach { id ->
                cleanup += Executable { client?.let { runBlocking {
                    assertTrue(withTimeout(5000) { it.watchManager.safeUnWatch(id) })
                } } }
            }
            subscriptions.forEach { subscription ->
                cleanup += Executable { subscription.dispose(); assertTrue(subscription.isDisposed) }
            }
            if (members.all { it.channel != null }) {
                val control = liveMembers().firstOrNull()?.channel
                if (control != null) {
                    keys.forEach { key -> cleanup += Executable {
                        KVGrpc.newBlockingStub(control).withDeadlineAfter(2, TimeUnit.SECONDS)
                            .deleteRange(Rpc.DeleteRangeRequest.newBuilder().setKey(ByteString.copyFromUtf8(key)).build())
                    } }
                    leases.forEach { id -> cleanup += Executable {
                        LeaseGrpc.newBlockingStub(control).withDeadlineAfter(2, TimeUnit.SECONDS)
                            .leaseRevoke(Rpc.LeaseRevokeRequest.newBuilder().setID(id).build())
                    } }
                }
            }
            cleanup += Executable {
                assertTimeoutPreemptively(Duration.ofSeconds(12), Executable { context.close() })
            }
            cleanup += Executable { assertFalse(context.isActive) }
            cleanup += Executable { client?.let {
                assertTrue(it.channel.isShutdown)
                assertTrue(it.channel.awaitTermination(2, TimeUnit.SECONDS))
                assertTrue(it.scheduler.isShutdown)
                assertTrue(it.scheduler.awaitTermination(2, TimeUnit.SECONDS))
            } }
            cleanup += Executable { watchExecutor?.let {
                assertTrue(it.isShutdown)
                assertTrue(it.awaitTermination(2, TimeUnit.SECONDS))
            } }
            // Fallback runs after lifecycle assertions, so it cannot turn a lifecycle defect green.
            cleanup += Executable { client?.channel?.shutdownNow() }
            cleanup += Executable { client?.scheduler?.shutdownNow() }
            cleanup += Executable { watchExecutor?.shutdownNow() }
            members.forEach { member ->
                cleanup += Executable { member.channel?.let {
                    it.shutdownNow()
                    assertTrue(it.awaitTermination(2, TimeUnit.SECONDS))
                } }
                cleanup += Executable {
                    assertTimeoutPreemptively(Duration.ofSeconds(15), Executable { member.container.stop() })
                }
                cleanup += Executable {
                    assertTimeoutPreemptively(Duration.ofSeconds(5), Executable {
                        assertFalse(member.container.isRunning)
                    })
                }
            }
            cleanup += Executable {
                assertTimeoutPreemptively(Duration.ofSeconds(5), Executable { network.close() })
            }
            try {
                assertAll("attempt all private etcd343 cluster cleanup", cleanup.stream())
            } finally {
                progress.shutdownNow()
            }
        }
    }

    companion object {
        private val log = KotlinLogging.logger {}
        private const val IMAGE = "gcr.io/etcd-development/etcd@sha256:3894798fdcc68d408401917bafb6bc98abf557bd474aabf0316f1e0722467a63"

        private fun nonce(label: String): ByteString = ByteString.copyFromUtf8("$label-${UUID.randomUUID()}")

        private suspend fun <T : kotlin.Any> Mono<T>.clusterAwait(): T = withTimeout(5000) { awaitSingle() }

        private suspend fun <T : kotlin.Any> eventually(
            phase: String,
            timeoutMillis: Long = 15000,
            observe: suspend () -> T?
        ): T {
            log.info { "Awaiting etcd343 cluster phase: $phase" }
            var lastTransient: StatusRuntimeException? = null
            try {
                return withTimeout(timeoutMillis) {
                    while (true) {
                        val value = try {
                            observe()
                        } catch (failure: StatusRuntimeException) {
                            if (failure.status.code != Status.Code.UNAVAILABLE &&
                                failure.status.code != Status.Code.DEADLINE_EXCEEDED) throw failure
                            lastTransient = failure
                            null
                        }
                        if (value != null) return@withTimeout value
                        delay(50)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("Unreachable")
                }
            } catch (failure: Throwable) {
                lastTransient?.let { failure.addSuppressed(it) }
                throw failure
            }
        }
    }
}
