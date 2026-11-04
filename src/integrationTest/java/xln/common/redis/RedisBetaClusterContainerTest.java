package xln.common.redis;

import com.google.protobuf.Any;
import com.google.protobuf.StringValue;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.SlotHash;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.redisson.api.RLockReactive;
import org.redisson.api.RPermitExpirableSemaphoreReactive;
import org.redisson.api.RedissonReactiveClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.CacheManager;
import org.springframework.cache.support.NullValue;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import xln.common.annotation.ReactiveCacheable;
import xln.common.cache.CacheController;
import xln.common.cache.CacheExpressionEvaluator;
import xln.common.cache.ReactiveCacheAspect;
import xln.common.cache.ReactiveRedisCache;
import xln.common.config.CacheConfig;
import xln.common.config.ServiceConfig;
import xln.common.proto.api.Api;
import xln.common.proto.command.Command;
import xln.common.serializer.GenericJackson2JsonRedisSerializerV2;
import xln.common.serializer.GenericJacksonRedisSerializerTest.SampleValue;
import xln.common.service.CacheService;
import xln.common.service.RateLimiter;
import xln.common.service.RedisService;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exact beta-version qualification, separate from the Redis 8.2.2 standalone regressions.
 * The exercised topology is three real Redis masters, zero replicas, in one private container/network.
 * It neither reconstructs beta membership nor qualifies replica failover or Redis security support.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
public class RedisBetaClusterContainerTest {

    private static final Logger log = LoggerFactory.getLogger(RedisBetaClusterContainerTest.class);
    private static final Duration COMMAND_DEADLINE = Duration.ofSeconds(10);
    private static final String CACHE = "beta-redis-reactive-cache";
    private static final String BASELINE = "/xln/common/serializer/boot2-baseline/";

    @Test
    public void owningSerializersReadHistoricalBytesAndWriteAcrossAllMasters() throws Exception {
        byte[] historical = resource(BASELINE + "v1-default-dto.json");
        byte[] customHistorical = resource(BASELINE + "v2-custom-dto.json");
        byte[] nullHistorical = resource(BASELINE + "v1-default-null-value.json");
        byte[] protobuf = resource("/xln/common/serializer/boot2-extended-baseline/protobuf-any.bin");
        assertEquals("4643c7b53506732f9112b8545c30af7f05003e3f46ecdd68349539b2c83a09eb",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(protobuf)));
        try (ClusterFixture fixture = new ClusterFixture(false, false)) {
            fixture.startService();
            // Preserve the characterized Any initialization order; do not repair its unrelated guard.
            var syncAny = fixture.service.getTemplate(fixture.server, Any.class);
            var reactiveAny = fixture.service.getReactiveTemplate(fixture.server, Any.class);
            var sync = fixture.service.getTemplate(fixture.server, Object.class);
            var reactive = fixture.service.getReactiveTemplate(fixture.server, Object.class);
            var strings = fixture.service.getTemplate(fixture.server, String.class);
            var reactiveStrings = fixture.service.getReactiveTemplate(fixture.server, String.class);
            var custom = fixture.service.createTemplate(fixture.server, new GenericJackson2JsonRedisSerializerV2("java_class"));
            RateLimiter limiter = new RateLimiter(fixture.service);
            assertNotNull(syncAny);
            assertNotNull(reactiveAny);
            assertNotNull(sync);
            assertNotNull(reactive);
            assertNotNull(custom);
            for (int node = 0; node < 3; node++) {
                String key = fixture.keyForNode(node, "historical");
                String hash = key + ":hash";
                fixture.set(node, key, historical);
                fixture.command(node, utf8("HSET"), utf8(hash), utf8("field"), historical);
                assertSample(call(() -> sync.opsForValue().get(key)), "synthetic", 7);
                assertSample(reactive.opsForValue().get(key).block(COMMAND_DEADLINE), "synthetic", 7);
                assertSample(call(() -> sync.opsForHash().get(hash, "field")), "synthetic", 7);
                assertSample(reactive.opsForHash().get(hash, "field").block(COMMAND_DEADLINE), "synthetic", 7);
                assertArrayEquals(historical, fixture.bytes(node, "GET", key));
                assertArrayEquals(historical, fixture.bytes(node, "HGET", hash, "field"));

                SampleValue updated = new SampleValue();
                updated.label = "cluster-updated";
                updated.count = 19;
                byte[] emitted = utf8("{\"@class\":\"" + SampleValue.class.getName()
                        + "\",\"label\":\"cluster-updated\",\"count\":19}");
                run(() -> {
                    sync.opsForValue().set(key, updated, Duration.ofMinutes(1));
                    sync.opsForHash().put(hash, "field", updated);
                });
                // Observe synchronous bytes and PTTL before a reactive rewrite can mask them.
                assertArrayEquals(emitted, fixture.bytes(node, "GET", key));
                assertArrayEquals(emitted, fixture.bytes(node, "HGET", hash, "field"));
                fixture.assertTtl(node, key, 60_000);
                assertSample(reactive.opsForValue().get(key).block(COMMAND_DEADLINE), "cluster-updated", 19);
                assertTrue(reactive.opsForValue().set(key, updated, Duration.ofMinutes(1)).block(COMMAND_DEADLINE));
                assertFalse(reactive.opsForHash().put(hash, "field", updated).block(COMMAND_DEADLINE));
                assertSample(call(() -> sync.opsForValue().get(key)), "cluster-updated", 19);
                assertArrayEquals(emitted, fixture.bytes(node, "GET", key));
                assertArrayEquals(emitted, fixture.bytes(node, "HGET", hash, "field"));
                fixture.assertTtl(node, key, 60_000);

                String customKey = key + ":custom";
                fixture.set(node, customKey, customHistorical);
                assertSample(custom.opsForValue().get(customKey).block(COMMAND_DEADLINE), "synthetic", 7);
                assertArrayEquals(customHistorical, fixture.bytes(node, "GET", customKey));
                assertTrue(custom.opsForValue().set(customKey, updated, Duration.ofMinutes(1)).block(COMMAND_DEADLINE));
                assertSample(custom.opsForValue().get(customKey).block(COMMAND_DEADLINE), "cluster-updated", 19);
                assertArrayEquals(utf8(new String(emitted, StandardCharsets.UTF_8).replace("@class", "java_class")),
                        fixture.bytes(node, "GET", customKey));
                fixture.assertTtl(node, customKey, 60_000);

                String nullKey = key + ":null";
                fixture.set(node, nullKey, nullHistorical);
                assertInstanceOf(NullValue.class, call(() -> sync.opsForValue().get(nullKey)));
                assertInstanceOf(NullValue.class, reactive.opsForValue().get(nullKey).block(COMMAND_DEADLINE));
                assertArrayEquals(nullHistorical, fixture.bytes(node, "GET", nullKey));

                String protoKey = key + ":proto";
                fixture.set(node, protoKey, protobuf);
                Any oldAny = assertInstanceOf(Any.class, call(() -> syncAny.opsForValue().get(protoKey)));
                assertArrayEquals(protobuf, oldAny.toByteArray());
                assertEquals(oldAny, reactiveAny.opsForValue().get(protoKey).block(COMMAND_DEADLINE));
                Any freshAny = Any.pack(Api.HttpApi.newBuilder().setUrl("/cluster/" + node).setMethod("PUT").build());
                run(() -> syncAny.opsForHash().put(hash, "proto", freshAny));
                assertArrayEquals(freshAny.toByteArray(), fixture.bytes(node, "HGET", hash, "proto"));
                assertEquals(freshAny, reactiveAny.opsForHash().get(hash, "proto").block(COMMAND_DEADLINE));
                assertTrue(reactiveAny.opsForValue().set(protoKey, freshAny).block(COMMAND_DEADLINE));
                assertEquals(freshAny, call(() -> syncAny.opsForValue().get(protoKey)));
                assertArrayEquals(freshAny.toByteArray(), fixture.bytes(node, "GET", protoKey));

                String stringKey = key + ":string";
                run(() -> strings.opsForValue().set(stringKey, "臺灣 café", Duration.ofMinutes(1)));
                assertArrayEquals(utf8("臺灣 café"), fixture.bytes(node, "GET", stringKey));
                fixture.assertTtl(node, stringKey, 60_000);
                assertEquals("臺灣 café", reactiveStrings.opsForValue().get(stringKey).block(COMMAND_DEADLINE));
                assertTrue(reactiveStrings.opsForValue().set(stringKey, "updated", Duration.ofMinutes(1)).block(COMMAND_DEADLINE));
                assertEquals("updated", call(() -> strings.opsForValue().get(stringKey)));
                assertArrayEquals(utf8("updated"), fixture.bytes(node, "GET", stringKey));
                fixture.assertTtl(node, stringKey, 60_000);
                String counter = key + ":lua-counter";
                assertEquals(1, limiter.acquireCount(counter, 60_000, false).block(COMMAND_DEADLINE).getCount());
                assertEquals(2, limiter.acquireCount(counter, 60_000, false).block(COMMAND_DEADLINE).getCount());
                fixture.assertTtl(node, counter, 60_000);
                assertEquals(1L, limiter.releaseCount(counter).block(COMMAND_DEADLINE));
                assertEquals(0L, limiter.releaseCount(counter).block(COMMAND_DEADLINE));
                assertEquals(0, fixture.number(node, "EXISTS", counter));
            }
        }
    }

    @Test
    public void owningLettuceFollowsAskMovedRefreshesTopologyAndReconnects() throws Exception {
        try (ClusterFixture fixture = new ClusterFixture(false, false)) {
            fixture.startService();
            var sync = fixture.service.getTemplate(fixture.server, String.class);
            var reactive = fixture.service.getReactiveTemplate(fixture.server, String.class);
            String key = fixture.keyForNode(0, "redirect");
            String hash = key + ":hash";
            int slot = SlotHash.getSlot(key);
            RedisClusterClient nativeClient = assertInstanceOf(RedisClusterClient.class, fixture.factory.getNativeClient());
            assertEquals(fixture.ids[0], nativeClient.getPartitions().getPartitionBySlot(slot).getNodeId());
            fixture.ok(1, "CLUSTER", "SETSLOT", Integer.toString(slot), "IMPORTING", fixture.ids[0]);
            fixture.ok(0, "CLUSTER", "SETSLOT", Integer.toString(slot), "MIGRATING", fixture.ids[1]);
            fixture.assertRedirect(0, key, "ASK", 1);
            run(() -> sync.opsForValue().set(key, "through-ask"));
            assertEquals("through-ask", reactive.opsForValue().get(key).block(COMMAND_DEADLINE));
            run(() -> sync.opsForHash().put(hash, "field", "ask-hash"));
            assertEquals("ask-hash", reactive.opsForHash().get(hash, "field").block(COMMAND_DEADLINE));
            fixture.assertRedirect(0, key, "ASK", 1);

            // Both keys were created on the importing master by ASKING, so no key migration is fabricated.
            for (int node : new int[]{1, 0, 2}) {
                fixture.ok(node, "CLUSTER", "SETSLOT", Integer.toString(slot), "NODE", fixture.ids[1]);
            }
            fixture.assertRedirect(0, key, "MOVED", 1);
            assertEquals("through-ask", call(() -> sync.opsForValue().get(key)));
            assertTrue(reactive.opsForValue().set(key, "through-moved").block(COMMAND_DEADLINE));
            assertEquals("through-moved", call(() -> sync.opsForValue().get(key)));
            // ASK can consume the adaptive refresh window; the owning configuration also refreshes every 30s.
            await("owning adaptive/periodic topology maps the moved slot", Duration.ofSeconds(45), () ->
                    fixture.ids[1].equals(nativeClient.getPartitions().getPartitionBySlot(slot).getNodeId()));
            assertArrayEquals(utf8("through-moved"), fixture.bytes(1, "GET", key));
            assertArrayEquals(utf8("ask-hash"), fixture.bytes(1, "HGET", hash, "field"));

            long disconnected = fixture.number(1, "CLIENT", "KILL", "TYPE", "normal", "SKIPME", "yes");
            assertTrue(disconnected > 0, "The fixture must actually disconnect an established owning client");
            assertEquals("through-moved", call(() -> sync.opsForValue().get(key)));
            assertEquals("ask-hash", reactive.opsForHash().get(hash, "field").block(COMMAND_DEADLINE));
            assertTrue(reactive.opsForValue().set(key, "reconnected").block(COMMAND_DEADLINE));
            assertEquals("reconnected", call(() -> sync.opsForValue().get(key)));
            assertArrayEquals(utf8("reconnected"), fixture.bytes(1, "GET", key));
        }
    }

    @Test
    public void owningReactiveCacheLoadsOnceAndPreservesNullMarkersAndTtl() throws Exception {
        try (ClusterFixture fixture = new ClusterFixture(false, false)) {
            CacheConfig config = new CacheConfig().setRedisCacheConfig(Map.of(CACHE,
                    new CacheConfig.RedisCacheConfig().setRedisServerName(fixture.server).setTtl(3000)
                            .setAddPrefix(false).setCacheWhenNull(true)));
            fixture.context.registerBean(CacheConfig.class, () -> config);
            fixture.context.registerBean(CacheService.class);
            fixture.context.registerBean("beta-caffeine-manager", CacheManager.class,
                    () -> fixture.context.getBean(CacheService.class).getCacheManager(CacheService.CAFFEINE_CACHE_MANAGER_NAME));
            fixture.context.register(CacheAspectConfiguration.class, ReactiveCacheAspect.class,
                    CacheExpressionEvaluator.class, ClusterLoader.class);
            fixture.startService();
            ClusterLoader loader = fixture.context.getBean(ClusterLoader.class);
            CacheService caches = fixture.context.getBean(CacheService.class);
            ReactiveRedisCache cache = assertInstanceOf(ReactiveRedisCache.class, caches.getCache(CACHE, CACHE));
            String key = fixture.keyForNode(2, "cache-load");
            assertEquals("loaded-1", loader.load(key).block(COMMAND_DEADLINE));
            assertEquals("loaded-1", loader.load(key).block(COMMAND_DEADLINE));
            assertEquals(1, loader.invocations());
            assertArrayEquals(utf8("\"loaded-1\""), fixture.bytes(2, "GET", key));
            fixture.assertTtl(2, key, 3000);

            String nullKey = fixture.keyForNode(1, "null-cache");
            assertNull(cache.putReactive(nullKey, null).block(COMMAND_DEADLINE));
            assertNull(cache.getReactive(nullKey).block(COMMAND_DEADLINE));
            byte[] nullBytes = fixture.bytes(1, "GET", nullKey);
            assertNotNull(nullBytes);
            assertTrue(new String(nullBytes, StandardCharsets.UTF_8).contains(NullValue.class.getName()));
            assertInstanceOf(NullValue.class, fixture.service.getReactiveTemplate(fixture.server, Object.class)
                    .opsForValue().get(nullKey).block(COMMAND_DEADLINE));
            fixture.assertTtl(1, nullKey, 3000);
            await("actual configured cache value and null marker expiry", COMMAND_DEADLINE,
                    () -> fixture.bytes(2, "GET", key) == null && fixture.bytes(1, "GET", nullKey) == null);
            assertEquals("loaded-2", loader.load(key).block(COMMAND_DEADLINE));
            assertEquals(2, loader.invocations());
            fixture.assertTtl(2, key, 3000);
        }
    }

    @Test
    public void owningClusterPublisherInvalidatesSelectedCaffeineKey() throws Exception {
        try (ClusterFixture fixture = new ClusterFixture(false, true)) {
            String selectedName = fixture.prefix + "selected";
            String otherName = fixture.prefix + "other";
            String topic = fixture.prefix + "events";
            CacheConfig config = new CacheConfig().setCaffeineConfig(Map.of(
                    selectedName, new CacheConfig.CaffeineConfig().setMaxSize(16),
                    otherName, new CacheConfig.CaffeineConfig().setMaxSize(16)))
                    .setCacheControllerConfig(new CacheConfig.CacheControllerConfig()
                            .setRedisServerName(fixture.server).setTopicPattern(topic).setPublisher(true).setSubscriber(true));
            fixture.context.registerBean(CacheConfig.class, () -> config);
            fixture.context.registerBean(CacheService.class);
            fixture.context.registerBean("beta-caffeine-manager", CacheManager.class,
                    () -> fixture.context.getBean(CacheService.class).getCacheManager(CacheService.CAFFEINE_CACHE_MANAGER_NAME));
            fixture.context.registerBean(CacheController.class, () -> new CacheController(
                    fixture.context.getBean(RedisService.class), fixture.context.getBean(CacheService.class), config));
            fixture.startService();
            CacheController controller = fixture.context.getBean(CacheController.class);
            Disposable owning = assertInstanceOf(Disposable.class, ReflectionTestUtils.getField(controller, "cacheSubscriber"));
            List<Object> received = new CopyOnWriteArrayList<>();
            Disposable observer = controller.subscribeMessageSrc(received::add);
            try {
                assertNotNull(observer);
                assertFalse(owning.isDisposed());
                await("authenticated cluster pattern subscription", COMMAND_DEADLINE, () -> fixture.patternCount() > 0);
                Api.HttpApi nonce = Api.HttpApi.newBuilder().setUrl("/beta-readiness/" + UUID.randomUUID()).build();
                run(() -> fixture.service.getMessagePublisher(fixture.server).publish(topic, nonce));
                await("correlated owning cluster publisher delivery", COMMAND_DEADLINE, () -> received.contains(Any.pack(nonce)));
                CacheService caches = fixture.context.getBean(CacheService.class);
                var selected = caches.getCache(CacheService.CAFFEINE_CACHE_MANAGER_NAME, selectedName);
                var other = caches.getCache(CacheService.CAFFEINE_CACHE_MANAGER_NAME, otherName);
                String key = fixture.prefix + "selected-key";
                selected.put(key, "first");
                selected.put("sibling", "retained");
                other.put(key, "other-retained");
                Command.CacheTask task = Command.CacheTask.newBuilder()
                        .setCacheManagerName(StringValue.of(CacheService.CAFFEINE_CACHE_MANAGER_NAME))
                        .setCacheName(StringValue.of(selectedName)).setKey(StringValue.of(key)).build();
                run(() -> controller.publishCacheInvalidation(task));
                await("owning publisher Caffeine invalidation", COMMAND_DEADLINE,
                        () -> received.contains(Any.pack(task)) && selected.get(key) == null);
                assertEquals("retained", selected.get("sibling", String.class));
                assertEquals("other-retained", other.get(key, String.class));

                // Prove Redis 4 cluster-wide propagation from a master with no local pattern subscriber.
                int remote = -1;
                for (int node = 0; node < 3; node++) {
                    if (fixture.number(node, "PUBSUB", "NUMPAT") == 0) {
                        remote = node;
                        break;
                    }
                }
                assertTrue(remote >= 0, "A distinct publisher master must be established, not assumed");
                String remoteKey = fixture.prefix + "remote-key";
                selected.put(remoteKey, "second");
                Command.CacheTask remoteTask = task.toBuilder().setKey(StringValue.of(remoteKey)).build();
                fixture.command(remote, utf8("PUBLISH"), utf8(topic), Any.pack(remoteTask).toByteArray());
                await("cross-master protobuf cache event and Caffeine effect", COMMAND_DEADLINE,
                        () -> received.contains(Any.pack(remoteTask)) && selected.get(remoteKey) == null);
                assertEquals("retained", selected.get("sibling", String.class));
                assertEquals("other-retained", other.get(key, String.class));
            } finally {
                if (observer != null) {
                    observer.dispose();
                    assertTrue(observer.isDisposed());
                }
            }
            fixture.closeContext();
            assertTrue(owning.isDisposed(), "The owning context must dispose its controller subscription");
            assertEquals(0, fixture.patternCount(), "The healthy cluster must no longer retain owning subscriptions");
        }
    }

    @Test
    public void owningRedissonSemaphoreAndLockReleaseAndShutdownIndependently() throws Exception {
        try (ClusterFixture fixture = new ClusterFixture(true, false)) {
            fixture.startService();
            RedissonReactiveClient redisson = fixture.service.getRedisson(fixture.server);
            assertNotNull(redisson);
            assertFalse(redisson.isShutdown());
            RPermitExpirableSemaphoreReactive semaphore = redisson.getPermitExpirableSemaphore(fixture.keyForNode(1, "permit"));
            RLockReactive lock = redisson.getLock(fixture.keyForNode(2, "lock"));
            String token = null;
            long lockOwner = 0;
            try {
                assertTrue(semaphore.trySetPermits(1).block(COMMAND_DEADLINE));
                token = semaphore.tryAcquire(0, 60, TimeUnit.SECONDS).block(COMMAND_DEADLINE);
                assertNotNull(token);
                assertEquals(0, semaphore.availablePermits().block(COMMAND_DEADLINE));
                assertNull(semaphore.tryAcquire(0, 60, TimeUnit.SECONDS).block(COMMAND_DEADLINE));
                assertTrue(semaphore.tryRelease(token).block(COMMAND_DEADLINE));
                token = null;
                assertEquals(1, semaphore.availablePermits().block(COMMAND_DEADLINE));
                assertTrue(lock.tryLock(0, 60, TimeUnit.SECONDS, 101).block(COMMAND_DEADLINE));
                lockOwner = 101;
                assertTrue(lock.isLocked().block(COMMAND_DEADLINE));
                assertFalse(lock.tryLock(0, 60, TimeUnit.SECONDS, 202).block(COMMAND_DEADLINE));
                lock.unlock(101).block(COMMAND_DEADLINE);
                lockOwner = 0;
                assertFalse(lock.isLocked().block(COMMAND_DEADLINE));
                assertTrue(lock.tryLock(0, 60, TimeUnit.SECONDS, 202).block(COMMAND_DEADLINE));
                lockOwner = 202;
                lock.unlock(202).block(COMMAND_DEADLINE);
                lockOwner = 0;
            } finally {
                String acquired = token;
                long acquiredLockOwner = lockOwner;
                assertAll("independent Redisson permit and lock cleanup",
                        () -> { if (acquired != null) semaphore.tryRelease(acquired).block(COMMAND_DEADLINE); },
                        () -> { if (acquiredLockOwner != 0) lock.unlock(acquiredLockOwner).block(COMMAND_DEADLINE); },
                        () -> semaphore.delete().block(COMMAND_DEADLINE));
            }
            fixture.closeContext();
            assertTrue(redisson.isShutdown(), "The owning service must shut down its distinct Redisson client");
            assertFalse(fixture.factory.isRunning(), "Lettuce shutdown is a separate owned resource assertion");
            assertEquals("PONG", fixture.text(0, "PING"), "Shutdown must be observed while the cluster is healthy");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    public static class CacheAspectConfiguration { }

    public static class ClusterLoader {
        private final AtomicInteger calls = new AtomicInteger();

        @ReactiveCacheable(cacheManagerID = CACHE, cacheName = CACHE, cacheKey = "#p0")
        public Mono<String> load(String key) {
            return Mono.fromSupplier(() -> "loaded-" + calls.incrementAndGet());
        }

        public int invocations() {
            return calls.get();
        }
    }

    private static void assertSample(Object restored, String label, int count) {
        SampleValue value = assertInstanceOf(SampleValue.class, restored);
        assertEquals(label, value.label);
        assertEquals(count, value.count);
    }

    private static byte[] resource(String path) throws IOException {
        try (InputStream input = RedisBetaClusterContainerTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "Missing immutable fixture: " + path);
            return input.readAllBytes();
        }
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
                log.info("Still waiting for {} ({} ms remaining)", phase,
                        TimeUnit.NANOSECONDS.toMillis(deadline - now));
                nextProgress = now + TimeUnit.SECONDS.toNanos(5);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        }
        log.info("Observed {}", phase);
    }

    private record RedisError(String message) { }

    private static class ClusterFixture implements AutoCloseable {
        // Official redis:4.0.10 manifest-list, read from registry on 2026-11-03. It includes native
        // linux/amd64 (f20ec679...) and linux/arm64/v8 (698a74e5...), with no newer-server fallback.
        private static final String IMAGE = "redis:4.0.10@sha256:096cff9e6024603decb2915ea3e501c63c5bb241e1b56830a52acfd488873843";
        private final Network network = Network.newNetwork();
        private final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withNetwork(network).withExposedPorts(6379, 6380, 6381).withReuse(false)
                .withCommand("sh", "-ec", "echo beta-cluster-bootstrap-ready; exec tail -f /dev/null")
                .waitingFor(Wait.forLogMessage(".*beta-cluster-bootstrap-ready.*\\n", 1))
                .withStartupTimeout(Duration.ofSeconds(30));
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final String password = UUID.randomUUID().toString();
        private final String prefix = "beta-redis:" + UUID.randomUUID() + ":";
        private final String server = prefix + "server";
        private final String[] ids = new String[3];
        private final boolean useRedisson;
        private final boolean pubsub;
        private RedisService service;
        private LettuceConnectionFactory factory;
        private RedissonReactiveClient redisson;
        private RedisMessageListenerContainer listener;

        private ClusterFixture(boolean useRedisson, boolean pubsub) throws Exception {
            this.useRedisson = useRedisson;
            this.pubsub = pubsub;
            try {
                log.info("Starting pinned Redis 4.0.10 three-master/zero-replica private cluster for {}", prefix);
                redis.start();
                // Redis 4 only advertises literal IPs. All bus peers share this container's loopback;
                // host-side clients use dynamically published ports, without replacing owning config.
                assertTrue(InetAddress.getByName(redis.getHost()).isLoopbackAddress(),
                        "This fixture requires a local Docker host; remote-host NAT is not qualified");
                for (int node = 0; node < 3; node++) {
                    String dir = "/tmp/beta-redis-" + node;
                    exec("mkdir", "-p", dir);
                    String config = "port " + (6379 + node) + "\nbind 0.0.0.0\nprotected-mode yes\n"
                            + "daemonize yes\npidfile " + dir + "/redis.pid\ndir " + dir + "\n"
                            + "logfile " + dir + "/redis.log\nappendonly no\nsave \"\"\n"
                            + "requirepass " + password + "\nmasterauth " + password + "\n"
                            + "cluster-enabled yes\ncluster-config-file nodes.conf\ncluster-node-timeout 5000\n"
                            + "cluster-announce-ip 127.0.0.1\ncluster-announce-port " + redis.getMappedPort(6379 + node)
                            + "\ncluster-announce-bus-port " + (16379 + node) + "\n";
                    redis.copyFileToContainer(Transferable.of(config), dir + "/redis.conf");
                    exec("redis-server", dir + "/redis.conf");
                    int current = node;
                    await("independent authenticated Redis master " + node, COMMAND_DEADLINE,
                            () -> authenticatedPingReady(current));
                    assertTrue(unauthenticatedPing(node).message().startsWith("NOAUTH"));
                    String info = text(node, "INFO", "server");
                    assertTrue(info.contains("redis_version:4.0.10\r\n"), "Exact server version must precede business assertions");
                    assertTrue(info.contains("redis_mode:cluster\r\n"));
                    ids[node] = text(node, "CLUSTER", "MYID");
                }
                for (int node = 1; node < 3; node++) {
                    ok(0, "CLUSTER", "MEET", "127.0.0.1", Integer.toString(6379 + node));
                }
                await("all three cluster bus peers discovered", COMMAND_DEADLINE,
                        () -> allInfoContains("cluster_known_nodes:3\r\n"));
                for (int node = 0; node < 3; node++) {
                    List<String> slots = new ArrayList<>(List.of("CLUSTER", "ADDSLOTS"));
                    int start = node * 16384 / 3;
                    int end = (node + 1) * 16384 / 3;
                    for (int slot = start; slot < end; slot++) {
                        slots.add(Integer.toString(slot));
                    }
                    ok(node, slots.toArray(String[]::new));
                }
                await("authenticated full-slot healthy three-master topology", Duration.ofSeconds(20),
                        () -> allInfoContains("cluster_state:ok\r\n") && allInfoContains("cluster_slots_ok:16384\r\n"));
                for (int node = 0; node < 3; node++) {
                    assertTrue(text(node, "CLUSTER", "INFO").contains("cluster_size:3\r\n"));
                    String topology = text(node, "CLUSTER", "NODES");
                    assertEquals(3, topology.lines().count());
                    assertTrue(topology.lines().allMatch(line -> line.split(" ")[2].contains("master")));
                    assertFalse(topology.contains("slave"), "This fixture explicitly has no replicas");
                }
                log.info("Healthy exact Redis 4.0.10; image={}, architecture={}, topology=3 masters/0 replicas, persistence=off", IMAGE,
                        exec("uname", "-m").trim());
                var config = new ServiceConfig.RedisServerConfig();
                config.setType(ServiceConfig.RedisServerConfig.RedisType.CLUSTER);
                config.setPassword(password);
                config.setURI(List.of(uri(0), uri(1), uri(2)));
                config.setUseRedisson(useRedisson);
                config.setPublisher(pubsub);
                config.setSubscriber(pubsub);
                var serviceConfig = new ServiceConfig();
                serviceConfig.getRedisConfig().setRedisServerConfigs(Map.of(server, config));
                serviceConfig.getRedisConfig().setRateLimitServer(server);
                context.registerBean(RedisService.class, () -> service = new RedisService(serviceConfig));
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
            if (useRedisson) {
                redisson = service.getRedisson(server);
                assertNotNull(redisson);
            }
            if (pubsub) {
                listener = service.getMessageListener(server);
                assertNotNull(listener);
                assertTrue(listener.isRunning());
            }
            try (var connection = call(factory::getConnection)) {
                assertEquals("PONG", call(connection::ping));
            }
            log.info("Owning RedisService CLUSTER configuration initialized for {}", prefix);
        }

        private String uri(int node) {
            return "redis://127.0.0.1:" + redis.getMappedPort(6379 + node);
        }

        private String keyForNode(int node, String purpose) {
            for (int candidate = 0; candidate < 16384; candidate++) {
                String key = prefix + "{" + purpose + "-" + candidate + "}:value";
                int slot = SlotHash.getSlot(key);
                if (slot >= node * 16384 / 3 && slot < (node + 1) * 16384 / 3) {
                    assertEquals(slot, number(0, "CLUSTER", "KEYSLOT", key));
                    return key;
                }
            }
            throw new AssertionError("No private key found for master " + node);
        }

        private boolean allInfoContains(String field) {
            for (int node = 0; node < 3; node++) {
                if (!text(node, "CLUSTER", "INFO").contains(field)) return false;
            }
            return true;
        }

        private String exec(String... args) {
            return call(() -> {
                var result = redis.execInContainer(args);
                assertEquals(0, result.getExitCode(), () -> "Redis fixture setup command failed: " + result.getStderr());
                return result.getStdout();
            });
        }

        private void set(int node, String key, byte[] bytes) {
            assertEquals("OK", string(command(node, utf8("SET"), utf8(key), bytes)));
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
            Object response = command(node, args);
            return response == null ? null : assertInstanceOf(byte[].class, response);
        }

        private void assertTtl(int node, String key, long maximum) {
            long ttl = number(node, "PTTL", key);
            assertTrue(ttl > 0 && ttl <= maximum, "Expected positive bounded PTTL, got " + ttl);
        }

        private void assertRedirect(int node, String key, String kind, int destination) {
            RedisError error = assertInstanceOf(RedisError.class, command(node, "GET", key));
            assertEquals(kind + " " + SlotHash.getSlot(key) + " 127.0.0.1:" + redis.getMappedPort(6379 + destination), error.message());
        }

        private long patternCount() {
            long count = 0;
            for (int node = 0; node < 3; node++) count += number(node, "PUBSUB", "NUMPAT");
            return count;
        }

        private RedisError unauthenticatedPing(int node) {
            return call(() -> {
                try (Socket socket = socket(node)) {
                    write(socket.getOutputStream(), new byte[][]{utf8("PING")});
                    return assertInstanceOf(RedisError.class, read(new BufferedInputStream(socket.getInputStream())));
                }
            });
        }

        private boolean authenticatedPingReady(int node) {
            try (Socket socket = socket(node)) {
                var input = new BufferedInputStream(socket.getInputStream());
                write(socket.getOutputStream(), new byte[][]{utf8("AUTH"), utf8(password)});
                assertEquals("OK", string(read(input)), "Readiness must authenticate before PING");
                write(socket.getOutputStream(), new byte[][]{utf8("PING")});
                return "PONG".equals(string(read(input)));
            } catch (IOException notListeningYet) {
                return false;
            }
        }

        private Object command(int node, String... args) {
            return command(node, Arrays.stream(args).map(RedisBetaClusterContainerTest::utf8).toArray(byte[][]::new));
        }

        private Object command(int node, byte[]... args) {
            return call(() -> {
                try (Socket socket = socket(node)) {
                    var input = new BufferedInputStream(socket.getInputStream());
                    write(socket.getOutputStream(), new byte[][]{utf8("AUTH"), utf8(password)});
                    assertEquals("OK", string(read(input)), "Independent fixture authentication must succeed");
                    write(socket.getOutputStream(), args);
                    return read(input);
                }
            });
        }

        private Socket socket(int node) throws IOException {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress("127.0.0.1", redis.getMappedPort(6379 + node)), 2000);
                socket.setSoTimeout(2000);
                return socket;
            } catch (IOException failure) {
                socket.close();
                throw failure;
            }
        }

        private static String string(Object response) {
            if (response instanceof byte[] bytes) return new String(bytes, StandardCharsets.UTF_8);
            return assertInstanceOf(String.class, response);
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
                    if (bytes.length != length || input.read() != '\r' || input.read() != '\n') {
                        throw new EOFException("Incomplete Redis fixture bulk response");
                    }
                    yield bytes;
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

        private void closeContext() {
            assertAll("owning beta Redis shutdown before fallback",
                    () -> run(context::close),
                    () -> assertFalse(context.isActive()),
                    () -> { if (factory != null) assertFalse(factory.isRunning(), "Owning context must stop Lettuce before fallback"); },
                    () -> { if (listener != null) assertFalse(listener.isRunning(), "Owning context must stop pub/sub before fallback"); },
                    () -> { if (redisson != null) assertTrue(redisson.isShutdown(), "Owning context must stop Redisson before fallback"); });
        }

        @Override
        public void close() {
            log.info("Closing owning Redis resources before private beta cluster cleanup for {}", prefix);
            assertAll("independent beta Redis cleanup",
                    () -> {
                        if (service != null) {
                            if (factory == null) factory = service.getConnectionFactory(server);
                            if (listener == null) listener = service.getMessageListener(server);
                            if (useRedisson && redisson == null && service.containsServer(server)) redisson = service.getRedisson(server);
                        }
                    },
                    this::closeContext,
                    () -> { if (listener != null) run(listener::stop); },
                    () -> { if (listener != null) run(listener::destroy); },
                    () -> { if (redisson != null && !redisson.isShutdown()) run(redisson::shutdown); },
                    () -> { if (factory != null) run(factory::destroy); },
                    () -> assertTimeoutPreemptively(Duration.ofSeconds(15), redis::stop),
                    () -> assertFalse(redis.isRunning(), "Private three-master Redis container must stop"),
                    () -> assertTimeoutPreemptively(Duration.ofSeconds(10), network::close));
        }
    }
}
