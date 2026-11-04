package xln.common.redis;

import io.lettuce.core.ReadFrom;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.SlotHash;
import io.lettuce.core.cluster.models.partitions.RedisClusterNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.redisson.api.RLockReactive;
import org.redisson.api.RPermitExpirableSemaphoreReactive;
import org.redisson.api.RedissonReactiveClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import xln.common.config.ServiceConfig;
import xln.common.serializer.GenericJacksonRedisSerializerTest.SampleValue;
import xln.common.service.RedisService;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Representative Redis 4.0.10 topology: three masters, each with one real replica, in one
 * private container/network. This is neither a discovered beta topology nor host-loss qualification.
 * Replica-only reads are qualified separately from primary-read recovery: promoting a shard's only
 * replica leaves that shard without a replica reader. No fallback to primary is added to that contract.
 * Existing historical data is replicated before owning client startup; cold empty-shard selection
 * before Lettuce refreshes a zero-offset replica snapshot is not qualified by the historical-read case.
 */
@Timeout(value = 240, unit = TimeUnit.SECONDS)
public class RedisBetaFailoverContainerTest {

    private static final Logger log = LoggerFactory.getLogger(RedisBetaFailoverContainerTest.class);
    private static final Duration COMMAND_DEADLINE = Duration.ofSeconds(10);
    private static final Duration FAILOVER_DEADLINE = Duration.ofSeconds(45);
    private static final long HISTORY_TTL = 120_000;

    @Test
    public void owningReplicaReadsPreserveHistoricalValuesAndTtl() throws Exception {
        byte[] historical = historicalSample();
        try (ReplicaFixture fixture = new ReplicaFixture(true, false)) {
            String[] keys = new String[3];
            // Lettuce excludes zero-offset replicas from read selection. Restore all historical shards
            // before its first topology snapshot, rather than seed them one by one after client startup.
            for (int master = 0; master < 3; master++) {
                String key = fixture.keyForMaster(master, "replica-history");
                keys[master] = key;
                fixture.seed(master, key, key + ":hash", historical);
                fixture.setWithTtl(master, key + ":reactive", historical, HISTORY_TTL);
                fixture.awaitReplication(master);
                assertTrue(Long.parseLong(fixture.info(master + 3, "replication").get("master_repl_offset")) > 0,
                        "The actual replica must contain a nonzero replicated history before owning client startup");
            }
            fixture.startService();
            assertSame(ReadFrom.REPLICA, fixture.factory.getClientConfiguration().getReadFrom().orElseThrow());
            RedisClusterClient nativeClient = assertInstanceOf(RedisClusterClient.class, fixture.factory.getNativeClient());
            for (int master = 0; master < 3; master++) {
                var primaryView = nativeClient.getPartitions().getMasterBySlot(SlotHash.getSlot(keys[master]));
                assertNotNull(primaryView);
                assertEquals(fixture.ids[master], primaryView.getNodeId());
                var replicaView = nativeClient.getPartitions().getPartitionByNodeId(fixture.ids[master + 3]);
                assertNotNull(replicaView, "Owning topology must include the independently observed real replica");
                assertTrue(replicaView.is(RedisClusterNode.NodeFlag.REPLICA));
                assertEquals(fixture.ids[master], replicaView.getSlaveOf());
                assertTrue(replicaView.getReplOffset() > 0, "Owning topology must see a positive replica offset");
                log.info("Owning replica topology matches actual node={} parent={} offset={}",
                        replicaView.getNodeId(), replicaView.getSlaveOf(), replicaView.getReplOffset());
            }
            var sync = fixture.service.getTemplate(fixture.server, Object.class);
            var reactive = fixture.service.getReactiveTemplate(fixture.server, Object.class);
            for (int master = 0; master < 3; master++) {
                int replica = master + 3;
                String key = keys[master];
                String reactiveKey = key + ":reactive";
                String hash = key + ":hash";
                fixture.awaitReplication(master);
                assertArrayEquals(historical, fixture.replicaBytes(replica, "GET", key));
                assertArrayEquals(historical, fixture.replicaBytes(replica, "GET", reactiveKey));
                assertArrayEquals(historical, fixture.replicaBytes(replica, "HGET", hash, "field"));
                long before = fixture.ttl(replica, true, key, HISTORY_TTL);
                try (ReplicaMonitor monitor = fixture.monitor(replica)) {
                    assertHistorical(call(() -> sync.opsForValue().get(key)));
                    monitor.assertObserved("GET", key);
                    assertHistorical(reactive.opsForValue().get(reactiveKey).block(COMMAND_DEADLINE));
                    monitor.assertObserved("GET", reactiveKey);
                    assertHistorical(call(() -> sync.opsForHash().get(hash, "field")));
                    monitor.assertObserved("HGET", hash);
                    assertHistorical(reactive.opsForHash().get(hash, "field").block(COMMAND_DEADLINE));
                    monitor.assertObserved("HGET", hash);
                    long owningTtl = call(() -> sync.getExpire(key, TimeUnit.MILLISECONDS));
                    assertTrue(owningTtl > 0 && owningTtl <= before, "Owning replica read must retain the existing TTL");
                    monitor.assertObserved("PTTL", key);
                }
                assertArrayEquals(historical, fixture.bytes(master, "GET", key));
                assertArrayEquals(historical, fixture.replicaBytes(replica, "GET", key));
                assertArrayEquals(historical, fixture.replicaBytes(replica, "HGET", hash, "field"));
                fixture.ttl(replica, true, key, before);
                fixture.ttl(replica, true, hash, HISTORY_TTL);
                assertEquals("slave", fixture.info(replica, "replication").get("role"));
                log.info("Owning sync/reactive historical reads observed on actual replica {} of master {}", replica, master);
            }
        }
    }

    @Test
    public void owningClientsRecoverAfterObservedReplicaPromotion() throws Exception {
        byte[] historical = historicalSample();
        // Primary reads allow this case to qualify recovery without fabricating a second replica
        // for the failed shard. The first case separately proves strict ReadFrom.REPLICA routing.
        try (ReplicaFixture fixture = new ReplicaFixture(false, true)) {
            fixture.startService();
            var sync = fixture.service.getTemplate(fixture.server, Object.class);
            var reactive = fixture.service.getReactiveTemplate(fixture.server, Object.class);
            LettuceConnectionFactory sameFactory = fixture.factory;
            RedisClusterClient sameNative = assertInstanceOf(RedisClusterClient.class, sameFactory.getNativeClient());
            RedissonReactiveClient sameRedisson = fixture.redisson;
            String key = fixture.keyForMaster(0, "promotion-history");
            String hash = key + ":hash";
            String semaphoreKey = key + ":permit";
            String lockKey = key + ":lock";
            fixture.seed(0, key, hash, historical);
            assertHistorical(call(() -> sync.opsForValue().get(key)));
            assertHistorical(reactive.opsForHash().get(hash, "field").block(COMMAND_DEADLINE));
            assertEquals(fixture.ids[0], sameNative.getPartitions().getPartitionBySlot(SlotHash.getSlot(key)).getNodeId());
            RPermitExpirableSemaphoreReactive semaphore = sameRedisson.getPermitExpirableSemaphore(semaphoreKey);
            RLockReactive lock = sameRedisson.getLock(lockKey);
            String token = null;
            long lockOwner = 0;
            try {
                assertTrue(semaphore.trySetPermits(1).block(COMMAND_DEADLINE));
                token = semaphore.tryAcquire(0, 120, TimeUnit.SECONDS).block(COMMAND_DEADLINE);
                assertNotNull(token);
                assertEquals(0, semaphore.availablePermits().block(COMMAND_DEADLINE));
                assertTrue(lock.tryLock(0, 120, TimeUnit.SECONDS, 101).block(COMMAND_DEADLINE));
                lockOwner = 101;
                fixture.awaitReplication(0);
                Map<String, String> replicatedLock = fixture.hash(0, false, lockKey);
                assertFalse(replicatedLock.isEmpty(), "A real held lock must exist before master loss");
                assertEquals(replicatedLock, fixture.hash(3, true, lockKey));
                byte[] replicatedPermits = fixture.bytes(0, "GET", semaphoreKey);
                assertNotNull(replicatedPermits);
                assertArrayEquals(replicatedPermits, fixture.replicaBytes(3, "GET", semaphoreKey));
                assertArrayEquals(historical, fixture.replicaBytes(3, "GET", key));
                assertArrayEquals(historical, fixture.replicaBytes(3, "HGET", hash, "field"));
                long before = fixture.ttl(0, false, key, HISTORY_TTL);
                long lockTtlBefore = fixture.ttl(3, true, lockKey, HISTORY_TTL);

                fixture.killMaster(0);
                fixture.awaitPromotion(0, 3, SlotHash.getSlot(key));
                assertEquals("master", fixture.info(3, "replication").get("role"));
                assertArrayEquals(historical, fixture.bytes(3, "GET", key));
                assertArrayEquals(historical, fixture.bytes(3, "HGET", hash, "field"));
                fixture.ttl(3, false, key, before);
                fixture.ttl(3, false, hash, HISTORY_TTL);
                assertEquals(replicatedLock, fixture.hash(3, false, lockKey));
                fixture.ttl(3, false, lockKey, lockTtlBefore);
                assertArrayEquals(replicatedPermits, fixture.bytes(3, "GET", semaphoreKey));

                await("same owning Lettuce topology discovers the independently promoted master", FAILOVER_DEADLINE,
                        () -> fixture.ids[3].equals(sameNative.getPartitions().getPartitionBySlot(SlotHash.getSlot(key)).getNodeId()));
                assertSame(sameFactory, fixture.service.getConnectionFactory(fixture.server));
                assertSame(sameNative, sameFactory.getNativeClient());
                assertSame(sameRedisson, fixture.service.getRedisson(fixture.server));
                assertHistorical(call(() -> sync.opsForValue().get(key)));
                assertHistorical(reactive.opsForHash().get(hash, "field").block(COMMAND_DEADLINE));
                String fresh = key + ":post-failover";
                SampleValue updated = new SampleValue();
                updated.label = "after-promotion";
                updated.count = 23;
                byte[] emitted = utf8("{\"@class\":\"" + SampleValue.class.getName()
                        + "\",\"label\":\"after-promotion\",\"count\":23}");
                run(() -> sync.opsForValue().set(fresh, updated, Duration.ofMinutes(1)));
                assertArrayEquals(emitted, fixture.bytes(3, "GET", fresh));
                fixture.ttl(3, false, fresh, 60_000);
                SampleValue restored = assertInstanceOf(SampleValue.class, reactive.opsForValue().get(fresh).block(COMMAND_DEADLINE));
                assertEquals("after-promotion", restored.label);
                assertEquals(23, restored.count);
                assertTrue(reactive.opsForValue().set(fresh, updated, Duration.ofMinutes(1)).block(COMMAND_DEADLINE));
                assertInstanceOf(SampleValue.class, call(() -> sync.opsForValue().get(fresh)));
                assertArrayEquals(emitted, fixture.bytes(3, "GET", fresh));
                fixture.ttl(3, false, fresh, 60_000);
                assertArrayEquals(historical, fixture.bytes(3, "GET", key));
                fixture.ttl(3, false, key, before);

                // The acquisition state was independently observed replicated before the cut.
                // Denial after promotion checks that this exercised loss did not duplicate a grant;
                // it does not assert linearizability for concurrent/in-flight writes at failure time.
                assertTrue(lock.isLocked().block(COMMAND_DEADLINE));
                assertFalse(lock.tryLock(0, 120, TimeUnit.SECONDS, 202).block(COMMAND_DEADLINE));
                assertEquals(0, semaphore.availablePermits().block(COMMAND_DEADLINE));
                assertNull(semaphore.tryAcquire(0, 120, TimeUnit.SECONDS).block(COMMAND_DEADLINE));
                assertTrue(semaphore.tryRelease(token).block(COMMAND_DEADLINE));
                token = null;
                assertEquals(1, semaphore.availablePermits().block(COMMAND_DEADLINE));
                lock.unlock(101).block(COMMAND_DEADLINE);
                lockOwner = 0;
                assertFalse(lock.isLocked().block(COMMAND_DEADLINE));
                String next = semaphore.tryAcquire(0, 120, TimeUnit.SECONDS).block(COMMAND_DEADLINE);
                assertNotNull(next);
                token = next;
                assertNull(semaphore.tryAcquire(0, 120, TimeUnit.SECONDS).block(COMMAND_DEADLINE));
                assertTrue(semaphore.tryRelease(token).block(COMMAND_DEADLINE));
                token = null;
                assertTrue(lock.tryLock(0, 120, TimeUnit.SECONDS, 202).block(COMMAND_DEADLINE));
                lockOwner = 202;
                assertFalse(lock.tryLock(0, 120, TimeUnit.SECONDS, 303).block(COMMAND_DEADLINE));
                lock.unlock(202).block(COMMAND_DEADLINE);
                lockOwner = 0;
                log.info("Same owning Lettuce/Redisson recovered after actual master loss and promotion; replicated grants retained");
            } finally {
                String acquired = token;
                long acquiredLockOwner = lockOwner;
                assertAll("independent failover synchronization cleanup",
                        () -> { if (acquired != null) semaphore.tryRelease(acquired).block(COMMAND_DEADLINE); },
                        () -> { if (acquiredLockOwner != 0) lock.unlock(acquiredLockOwner).block(COMMAND_DEADLINE); },
                        () -> semaphore.delete().block(COMMAND_DEADLINE));
            }
        }
    }

    private static byte[] historicalSample() throws IOException {
        try (InputStream input = RedisBetaFailoverContainerTest.class.getResourceAsStream(
                "/xln/common/serializer/boot2-baseline/v1-default-dto.json")) {
            assertNotNull(input, "The immutable original-writer fixture must be available");
            return input.readAllBytes();
        }
    }

    private static void assertHistorical(Object value) {
        SampleValue restored = assertInstanceOf(SampleValue.class, value);
        assertEquals("synthetic", restored.label);
        assertEquals(7, restored.count);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static <T> T call(ThrowingSupplier<T> command) {
        return assertTimeoutPreemptively(COMMAND_DEADLINE, command);
    }

    private static void run(Executable command) {
        assertTimeoutPreemptively(COMMAND_DEADLINE, command);
    }

    private static void await(String phase, Duration timeout, BooleanSupplier condition) {
        log.info("Waiting with deadline for {}", phase);
        long deadline = System.nanoTime() + timeout.toNanos();
        long nextProgress = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Deadline exceeded: " + phase);
            assertFalse(Thread.currentThread().isInterrupted(), "Interrupted while waiting: " + phase);
            long now = System.nanoTime();
            if (now >= nextProgress) {
                log.info("Still waiting for {} ({} ms remaining)", phase, TimeUnit.NANOSECONDS.toMillis(deadline - now));
                nextProgress = now + TimeUnit.SECONDS.toNanos(5);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        }
        log.info("Observed {}", phase);
    }

    private record RedisError(String message) { }

    private static class PortReservation implements AutoCloseable {
        private final List<ServerSocket> sockets = new ArrayList<>();
        private final List<Integer> ports = new ArrayList<>();

        private PortReservation() throws IOException {
            try {
                // macOS allocates port zero from 49152..65535, which can stay above Redis 4's
                // maximum client port (55535). Probe dynamic low ports instead of rejecting
                // OS-assigned ephemeral ports until the allocator happens to wrap. Keep both client
                // and client+10000 bus ports below Rancher's Linux ephemeral range (32768..60999):
                // host-side reservations cannot detect sockets in the Docker VM's namespace.
                int minimum = 10_240;
                int range = 10_000;
                int start = ThreadLocalRandom.current().nextInt(range);
                BindException lastConflict = null;
                for (int attempt = 0; ports.size() < 6 && attempt < 384; attempt++) {
                    int port = minimum + (start + attempt) % range;
                    // Redis 4 listens for cluster traffic at client+10000, regardless of announcements.
                    try {
                        ServerSocket client = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
                        try {
                            ServerSocket bus = new ServerSocket(port + 10_000, 1, InetAddress.getByName("127.0.0.1"));
                            sockets.add(client);
                            sockets.add(bus);
                            ports.add(port);
                        } catch (IOException | RuntimeException | Error failure) {
                            try {
                                client.close();
                            } catch (IOException cleanup) {
                                failure.addSuppressed(cleanup);
                            }
                            throw failure;
                        }
                    } catch (BindException unavailablePair) {
                        lastConflict = unavailablePair;
                    }
                }
                if (ports.size() != 6) {
                    log.warn("Redis port reservation exhausted 384 candidates in {}..{}; reserved {} of six client/bus pairs",
                            minimum, minimum + range - 1, ports.size());
                    throw new IOException("Unable to reserve six Redis client/bus pairs after 384 dynamic candidates in "
                            + minimum + ".." + (minimum + range - 1) + "; reserved=" + ports.size(), lastConflict);
                }
                log.info("Reserved six dynamic low Redis client ports {} with distinct checked client+10000 bus ports", ports);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    close();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            for (ServerSocket socket : sockets) {
                try {
                    socket.close();
                } catch (IOException cleanup) {
                    if (failure == null) failure = cleanup;
                    else failure.addSuppressed(cleanup);
                }
            }
            if (failure != null) throw failure;
        }
    }

    private static class ReplicaMonitor implements AutoCloseable {
        private final Socket socket;
        private final InputStream input;
        private final int replica;

        private ReplicaMonitor(Socket socket, InputStream input, int replica) {
            this.socket = socket;
            this.input = input;
            this.replica = replica;
        }

        private void assertObserved(String verb, String key) {
            log.info("Awaiting correlated owning {} on replica {}", verb, replica);
            call(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                String expected = "\"" + verb.toLowerCase(Locale.ROOT) + "\" \"" + key.toLowerCase(Locale.ROOT) + "\"";
                while (System.nanoTime() < deadline) {
                    try {
                        Object event = ReplicaFixture.read(input);
                        String line = assertInstanceOf(String.class, event).toLowerCase(Locale.ROOT);
                        if (line.contains(expected)) return null;
                    } catch (SocketTimeoutException noEventYet) {
                        // Poll within the fixed monitor deadline; never dump authentication or payload lines.
                    }
                }
                fail("Owning " + verb + " was not observed on actual replica " + replica);
                return null;
            });
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static class ReplicaFixture implements AutoCloseable {
        // Official 4.0.10 manifest-list, previously verified to contain native linux/arm64/v8 and amd64.
        private static final String IMAGE = "redis:4.0.10@sha256:096cff9e6024603decb2915ea3e501c63c5bb241e1b56830a52acfd488873843";
        private final Network network = Network.newNetwork();
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final String password = UUID.randomUUID().toString();
        private final String prefix = "beta-failover:" + UUID.randomUUID() + ":";
        private final String server = prefix + "server";
        private final String[] ids = new String[6];
        private final boolean useRedisson;
        private final boolean replicaReads;
        private List<Integer> ports;
        private GenericContainer<?> redis;
        private RedisService service;
        private LettuceConnectionFactory factory;
        private RedissonReactiveClient redisson;

        private ReplicaFixture(boolean replicaReads, boolean useRedisson) throws Exception {
            this.replicaReads = replicaReads;
            this.useRedisson = useRedisson;
            try {
                try (PortReservation reservation = new PortReservation()) {
                    ports = List.copyOf(reservation.ports);
                    redis = new GenericContainer<>(DockerImageName.parse(IMAGE)).withNetwork(network)
                            .withExposedPorts(ports.toArray(Integer[]::new)).withReuse(false)
                            .withCommand("sh", "-ec", "echo beta-replica-bootstrap-ready; exec tail -f /dev/null")
                            .waitingFor(Wait.forLogMessage(".*beta-replica-bootstrap-ready.*\\n", 1))
                            .withStartupTimeout(Duration.ofSeconds(30));
                    // Same dynamically reserved host/container ports make advertised endpoints reachable
                    // by both host-side owning clients and real intra-container replication connections.
                    redis.setPortBindings(ports.stream().map(port -> "127.0.0.1:" + port + ":" + port).toList());
                }
                // Reservations are released immediately before Docker binds them. A competing bind is
                // an explicit bounded startup failure, never a skipped or substituted topology.
                log.info("Starting pinned Redis 4.0.10 representative 3-master/3-replica cluster for {}", prefix);
                redis.start();
                assertTrue(InetAddress.getByName(redis.getHost()).isLoopbackAddress(), "This fixture requires a local Docker host");
                for (int node = 0; node < 6; node++) {
                    assertEquals(ports.get(node), redis.getMappedPort(ports.get(node)));
                    String dir = dir(node);
                    exec("mkdir", "-p", dir);
                    String config = "port " + ports.get(node) + "\nbind 0.0.0.0\nprotected-mode yes\n"
                            + "daemonize yes\npidfile " + dir + "/redis.pid\ndir " + dir + "\nlogfile " + dir + "/redis.log\n"
                            + "appendonly no\nsave \"\"\nrequirepass " + password + "\nmasterauth " + password + "\n"
                            + "cluster-enabled yes\ncluster-config-file nodes.conf\ncluster-node-timeout 5000\n"
                            + "cluster-announce-ip 127.0.0.1\ncluster-announce-port " + ports.get(node)
                            + "\ncluster-announce-bus-port " + (ports.get(node) + 10_000) + "\n";
                    redis.copyFileToContainer(Transferable.of(config), dir + "/redis.conf");
                    exec("redis-server", dir + "/redis.conf");
                    int current = node;
                    await("authenticated exact-version node " + node, COMMAND_DEADLINE, () -> pingReady(current));
                    assertTrue(info(node, "server").get("redis_version").equals("4.0.10"));
                    assertEquals("cluster", info(node, "server").get("redis_mode"));
                    assertUnauthenticatedRejected(node);
                    ids[node] = text(node, "CLUSTER", "MYID");
                }
                for (int node = 1; node < 6; node++) ok(0, "CLUSTER", "MEET", "127.0.0.1", ports.get(node).toString());
                await("six actual Redis cluster bus peers", COMMAND_DEADLINE,
                        () -> allClusterField("cluster_known_nodes", "6"));
                for (int master = 0; master < 3; master++) {
                    List<String> slots = new ArrayList<>(List.of("CLUSTER", "ADDSLOTS"));
                    for (int slot = master * 16384 / 3; slot < (master + 1) * 16384 / 3; slot++) slots.add(Integer.toString(slot));
                    ok(master, slots.toArray(String[]::new));
                }
                for (int master = 0; master < 3; master++) ok(master + 3, "CLUSTER", "REPLICATE", ids[master]);
                await("full-slot healthy six-node cluster", Duration.ofSeconds(20),
                        () -> allClusterField("cluster_state", "ok") && allClusterField("cluster_slots_ok", "16384"));
                for (int master = 0; master < 3; master++) awaitReplication(master);
                await("all six nodes agree on three master/replica pairs", COMMAND_DEADLINE, this::topologyReady);
                assertTopology();
                log.info("Healthy Redis 4.0.10; image={}, architecture={}, topology=3 masters/3 replicas, node-timeout=5000ms", IMAGE,
                        exec("uname", "-m").trim());
                var serverConfig = new ServiceConfig.RedisServerConfig();
                serverConfig.setType(ServiceConfig.RedisServerConfig.RedisType.CLUSTER);
                serverConfig.setPassword(password);
                serverConfig.setURI(List.of(uri(0), uri(1), uri(2)));
                serverConfig.setSlaveRead(replicaReads);
                serverConfig.setUseRedisson(useRedisson);
                var config = new ServiceConfig();
                config.getRedisConfig().setRedisServerConfigs(Map.of(server, serverConfig));
                context.registerBean(RedisService.class, () -> service = new RedisService(config));
            } catch (Exception | Error failure) {
                try {
                    close();
                } catch (Throwable cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private void startService() {
            run(context::refresh);
            service = context.getBean(RedisService.class);
            factory = service.getConnectionFactory(server);
            assertNotNull(factory);
            assertTrue(factory.getClusterConfiguration().getPassword().isPresent());
            if (replicaReads) assertSame(ReadFrom.REPLICA, factory.getClientConfiguration().getReadFrom().orElseThrow());
            else assertTrue(factory.getClientConfiguration().getReadFrom().isEmpty(), "Failover case uses owning default primary reads");
            if (useRedisson) {
                redisson = service.getRedisson(server);
                assertNotNull(redisson);
                assertFalse(redisson.isShutdown());
            }
            try (var connection = call(factory::getConnection)) {
                assertEquals("PONG", call(connection::ping));
            }
            log.info("Owning cluster initialized; replicaReads={}, independentRedisson={}", replicaReads, useRedisson);
        }

        private void assertTopology() {
            for (int observer = 0; observer < 6; observer++) {
                List<String[]> rows = text(observer, "CLUSTER", "NODES").lines().map(line -> line.split(" ")).toList();
                assertEquals(6, rows.size());
                assertEquals(3, rows.stream().filter(row -> row[2].contains("master")).count());
                assertEquals(3, rows.stream().filter(row -> row[2].contains("slave")).count());
                for (int master = 0; master < 3; master++) {
                    int current = master;
                    String[] replica = rows.stream().filter(row -> row[0].equals(ids[current + 3])).findFirst().orElseThrow();
                    assertTrue(replica[2].contains("slave"));
                    assertEquals(ids[master], replica[3]);
                    assertEquals(ids[master], mappedNodeId(observer, master * 16384 / 3));
                }
            }
        }

        private boolean topologyReady() {
            for (int observer = 0; observer < 6; observer++) {
                List<String[]> rows = text(observer, "CLUSTER", "NODES").lines().map(line -> line.split(" ")).toList();
                if (rows.size() != 6 || rows.stream().filter(row -> row[2].contains("master")).count() != 3
                        || rows.stream().filter(row -> row[2].contains("slave")).count() != 3) return false;
                for (int master = 0; master < 3; master++) {
                    int current = master;
                    if (rows.stream().noneMatch(row -> row[0].equals(ids[current + 3])
                            && row[2].contains("slave") && row[3].equals(ids[current]))) return false;
                }
            }
            return true;
        }

        private void awaitReplication(int master) {
            long requiredOffset = Long.parseLong(info(master, "replication").get("master_repl_offset"));
            await("actual replica link/sync/offset for master " + master, Duration.ofSeconds(20), () -> {
                Map<String, String> replica = info(master + 3, "replication");
                return "slave".equals(replica.get("role")) && "up".equals(replica.get("master_link_status"))
                        && "0".equals(replica.get("master_sync_in_progress"))
                        && Long.parseLong(replica.getOrDefault("slave_repl_offset", "-1")) >= requiredOffset;
            });
            assertEquals("1", info(master, "replication").get("connected_slaves"));
        }

        private void killMaster(int master) {
            assertEquals("master", info(master, "replication").get("role"));
            String pid = exec("cat", dir(master) + "/redis.pid").trim();
            assertTrue(pid.matches("[1-9][0-9]*"), "Only the fixture-owned Redis process may be killed");
            log.info("Failing actual Redis master process {}", master);
            exec("sh", "-ec", "kill -KILL " + pid);
            await("actual failed master no longer answers authenticated PING", COMMAND_DEADLINE, () -> !pingReady(master));
        }

        private void awaitPromotion(int failedMaster, int replica, int slot) {
            await("independent replica promotion and slot remap after master process loss", FAILOVER_DEADLINE, () -> {
                if (!"master".equals(info(replica, "replication").get("role"))) return false;
                for (int observer : new int[]{1, 2, replica}) {
                    if (!"ok".equals(info(observer, "cluster").get("cluster_state"))) return false;
                    if (!ids[replica].equals(mappedNodeId(observer, slot))) return false;
                }
                return true;
            });
            assertFalse(pingReady(failedMaster), "The original master stays failed; this is a genuine promotion");
            assertEquals("0", info(replica, "replication").get("connected_slaves"),
                    "The promoted shard now has no replica; strict replica-read availability is not claimed");
            log.info("Observed actual replica {} promoted and slot {} remapped on all surviving masters", replica, slot);
        }

        private String mappedNodeId(int observer, int slot) {
            List<?> ranges = assertInstanceOf(List.class, command(observer, "CLUSTER", "SLOTS"));
            for (Object entry : ranges) {
                List<?> range = assertInstanceOf(List.class, entry);
                long start = assertInstanceOf(Long.class, range.get(0));
                long end = assertInstanceOf(Long.class, range.get(1));
                if (slot >= start && slot <= end) {
                    List<?> master = assertInstanceOf(List.class, range.get(2));
                    return string(master.get(2));
                }
            }
            return "unassigned";
        }

        private String keyForMaster(int master, String purpose) {
            for (int candidate = 0; candidate < 16384; candidate++) {
                String key = prefix + "{" + purpose + "-" + candidate + "}:value";
                int slot = SlotHash.getSlot(key);
                if (slot >= master * 16384 / 3 && slot < (master + 1) * 16384 / 3) {
                    assertEquals(ids[master], mappedNodeId(0, slot));
                    return key;
                }
            }
            throw new AssertionError("No private key found for master " + master);
        }

        private void seed(int master, String key, String hash, byte[] historical) {
            setWithTtl(master, key, historical, HISTORY_TTL);
            assertEquals(1L, command(master, utf8("HSET"), utf8(hash), utf8("field"), historical));
            assertEquals(1, number(master, "PEXPIRE", hash, Long.toString(HISTORY_TTL)));
            assertArrayEquals(historical, bytes(master, "GET", key));
            assertArrayEquals(historical, bytes(master, "HGET", hash, "field"));
        }

        private void setWithTtl(int master, String key, byte[] value, long ttl) {
            assertEquals("OK", string(raw(master, false, utf8("SET"), utf8(key), value, utf8("PX"), utf8(Long.toString(ttl)))));
        }

        private long ttl(int node, boolean readOnly, String key, long maximum) {
            long ttl = assertInstanceOf(Long.class, raw(node, readOnly, utf8("PTTL"), utf8(key)));
            assertTrue(ttl > 0 && ttl <= maximum, "Historical/synchronization TTL must remain positive without extension: " + ttl);
            return ttl;
        }

        private Map<String, String> hash(int node, boolean readOnly, String key) {
            List<?> fields = assertInstanceOf(List.class, raw(node, readOnly, utf8("HGETALL"), utf8(key)));
            assertEquals(0, fields.size() % 2);
            Map<String, String> values = new LinkedHashMap<>();
            for (int index = 0; index < fields.size(); index += 2) values.put(string(fields.get(index)), string(fields.get(index + 1)));
            return values;
        }

        private Map<String, String> info(int node, String section) {
            Map<String, String> fields = new LinkedHashMap<>();
            String response = section.equals("cluster") ? text(node, "CLUSTER", "INFO") : text(node, "INFO", section);
            for (String line : response.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0) fields.put(line.substring(0, colon), line.substring(colon + 1));
            }
            return fields;
        }

        private boolean allClusterField(String name, String value) {
            for (int node = 0; node < 6; node++) if (!value.equals(info(node, "cluster").get(name))) return false;
            return true;
        }

        private ReplicaMonitor monitor(int replica) {
            assertEquals("slave", info(replica, "replication").get("role"));
            return call(() -> {
                Socket socket = socket(replica);
                try {
                    var input = new BufferedInputStream(socket.getInputStream());
                    authenticate(socket, input);
                    write(socket.getOutputStream(), new byte[][]{utf8("MONITOR")});
                    assertEquals("OK", string(read(input)), "Replica MONITOR must be ready before the owning read");
                    return new ReplicaMonitor(socket, input, replica);
                } catch (Exception | Error failure) {
                    socket.close();
                    throw failure;
                }
            });
        }

        private String exec(String... args) {
            return call(() -> {
                var result = redis.execInContainer(args);
                assertEquals(0, result.getExitCode(), () -> "Redis fixture setup failed: " + result.getStderr());
                return result.getStdout();
            });
        }

        private String dir(int node) {
            return "/tmp/beta-replica-" + node;
        }

        private String uri(int node) {
            return "redis://127.0.0.1:" + ports.get(node);
        }

        private void ok(int node, String... args) {
            assertEquals("OK", text(node, args));
        }

        private String text(int node, String... args) {
            return string(command(node, args));
        }

        private long number(int node, String... args) {
            return assertInstanceOf(Long.class, command(node, args));
        }

        private byte[] bytes(int node, String... args) {
            Object result = command(node, args);
            return result == null ? null : assertInstanceOf(byte[].class, result);
        }

        private byte[] replicaBytes(int node, String... args) {
            Object result = raw(node, true, Arrays.stream(args).map(RedisBetaFailoverContainerTest::utf8).toArray(byte[][]::new));
            return result == null ? null : assertInstanceOf(byte[].class, result);
        }

        private Object command(int node, String... args) {
            return raw(node, false, Arrays.stream(args).map(RedisBetaFailoverContainerTest::utf8).toArray(byte[][]::new));
        }

        private Object command(int node, byte[]... args) {
            return raw(node, false, args);
        }

        private Object raw(int node, boolean readOnly, byte[]... args) {
            return call(() -> {
                try (Socket socket = socket(node)) {
                    var input = new BufferedInputStream(socket.getInputStream());
                    authenticate(socket, input);
                    if (readOnly) {
                        write(socket.getOutputStream(), new byte[][]{utf8("READONLY")});
                        assertEquals("OK", string(read(input)));
                    }
                    write(socket.getOutputStream(), args);
                    return read(input);
                }
            });
        }

        private void authenticate(Socket socket, InputStream input) throws IOException {
            write(socket.getOutputStream(), new byte[][]{utf8("AUTH"), utf8(password)});
            assertEquals("OK", string(read(input)), "Independent fixture commands must authenticate");
        }

        private boolean pingReady(int node) {
            try (Socket socket = socket(node)) {
                var input = new BufferedInputStream(socket.getInputStream());
                authenticate(socket, input);
                write(socket.getOutputStream(), new byte[][]{utf8("PING")});
                return "PONG".equals(string(read(input)));
            } catch (IOException notListening) {
                return false;
            }
        }

        private void assertUnauthenticatedRejected(int node) {
            call(() -> {
                try (Socket socket = socket(node)) {
                    write(socket.getOutputStream(), new byte[][]{utf8("PING")});
                    RedisError error = assertInstanceOf(RedisError.class, read(new BufferedInputStream(socket.getInputStream())));
                    assertTrue(error.message().startsWith("NOAUTH"));
                    return null;
                }
            });
        }

        private Socket socket(int node) throws IOException {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress("127.0.0.1", ports.get(node)), 2000);
                socket.setSoTimeout(1000);
                return socket;
            } catch (IOException failure) {
                socket.close();
                throw failure;
            }
        }

        private static String string(Object value) {
            if (value instanceof byte[] bytes) return new String(bytes, StandardCharsets.UTF_8);
            return assertInstanceOf(String.class, value);
        }

        private static void write(OutputStream output, byte[][] args) throws IOException {
            output.write(utf8("*" + args.length + "\r\n"));
            for (byte[] arg : args) {
                output.write(utf8("$" + arg.length + "\r\n"));
                output.write(arg);
                output.write(utf8("\r\n"));
            }
            output.flush();
        }

        private static Object read(InputStream input) throws IOException {
            int type = input.read();
            if (type == -1) throw new EOFException("Redis fixture closed before RESP response");
            String header = line(input);
            return switch (type) {
                case '+' -> header;
                case '-' -> new RedisError(header);
                case ':' -> Long.parseLong(header);
                case '$' -> {
                    int length = Integer.parseInt(header);
                    if (length == -1) yield null;
                    assertTrue(length >= 0 && length <= 1_048_576, "Unexpected fixture bulk length");
                    byte[] bytes = input.readNBytes(length);
                    if (bytes.length != length || input.read() != '\r' || input.read() != '\n') throw new EOFException("Incomplete Redis bulk response");
                    yield bytes;
                }
                case '*' -> {
                    int count = Integer.parseInt(header);
                    assertTrue(count >= 0 && count <= 16_384, "Unexpected fixture array length");
                    List<Object> values = new ArrayList<>();
                    for (int index = 0; index < count; index++) values.add(read(input));
                    yield values;
                }
                default -> throw new IOException("Unexpected Redis fixture RESP type: " + (char) type);
            };
        }

        private static String line(InputStream input) throws IOException {
            StringBuilder result = new StringBuilder();
            while (result.length() < 1_048_576) {
                int next = input.read();
                if (next == -1) throw new EOFException("Incomplete Redis fixture RESP header");
                if (next == '\r') {
                    if (input.read() != '\n') throw new IOException("Malformed Redis fixture RESP header");
                    return result.toString();
                }
                result.append((char) next);
            }
            throw new IOException("Oversized Redis fixture RESP header");
        }

        @Override
        public void close() {
            log.info("Closing owning clients before six-node Redis fixture cleanup for {}", prefix);
            assertAll("independent Redis replica/failover cleanup",
                    () -> {
                        if (service != null) {
                            if (factory == null) factory = service.getConnectionFactory(server);
                            if (useRedisson && redisson == null && service.containsServer(server)) redisson = service.getRedisson(server);
                        }
                    },
                    () -> run(context::close),
                    () -> assertFalse(context.isActive()),
                    () -> { if (factory != null) assertFalse(factory.isRunning(), "Owning context must stop Lettuce before fallback"); },
                    () -> { if (redisson != null) assertTrue(redisson.isShutdown(), "Owning context must stop Redisson before fallback"); },
                    () -> { if (redisson != null && !redisson.isShutdown()) run(redisson::shutdown); },
                    () -> { if (factory != null) run(factory::destroy); },
                    () -> { if (redis != null) assertTimeoutPreemptively(Duration.ofSeconds(15), redis::stop); },
                    () -> { if (redis != null) assertFalse(redis.isRunning(), "All six private Redis processes must stop with their container"); },
                    () -> assertTimeoutPreemptively(Duration.ofSeconds(10), network::close));
        }
    }
}
