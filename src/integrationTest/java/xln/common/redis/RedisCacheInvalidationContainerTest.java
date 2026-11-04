package xln.common.redis;

import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.StringValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import reactor.core.Disposable;
import xln.common.cache.CacheController;
import xln.common.config.CacheConfig;
import xln.common.config.ServiceConfig;
import xln.common.proto.api.Api;
import xln.common.proto.command.Command;
import xln.common.service.CacheService;
import xln.common.service.RedisService;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 90, unit = TimeUnit.SECONDS)
public class RedisCacheInvalidationContainerTest {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheInvalidationContainerTest.class);
    private static final Duration COMMAND_DEADLINE = Duration.ofSeconds(10);

    @Test
    public void cacheEventsInvalidateOnlySelectedCaffeineKeyAfterReadiness() throws Exception {
        try (RedisFixture fixture = new RedisFixture()) {
            String selectedKey = fixture.key("selected");
            String siblingKey = fixture.key("sibling");
            String otherKey = fixture.key("other");
            fixture.selected.put(selectedKey, "selected-value");
            fixture.selected.put(siblingKey, "sibling-value");
            fixture.other.put(otherKey, "other-value");
            fixture.awaitDeliveryReadiness();
            assertEquals("selected-value", fixture.selected.get(selectedKey, String.class));
            assertEquals("sibling-value", fixture.selected.get(siblingKey, String.class));
            assertEquals("other-value", fixture.other.get(otherKey, String.class));

            Command.CacheTask task = fixture.managerTask().setCacheName(StringValue.of(fixture.selectedName))
                    .setKey(StringValue.of(selectedKey)).build();
            assertTrue(task.hasCacheName());
            assertTrue(task.hasKey());
            fixture.publishAndAwait(task, () -> fixture.selected.get(selectedKey) == null);
            assertFalse(fixture.local(fixture.selectedName).containsKey(selectedKey));
            assertEquals("sibling-value", fixture.selected.get(siblingKey, String.class));
            assertEquals("sibling-value", fixture.local(fixture.selectedName).get(siblingKey));
            assertEquals("other-value", fixture.other.get(otherKey, String.class));
            assertEquals("other-value", fixture.local(fixture.otherName).get(otherKey));
        }
    }

    @Test
    public void cacheEventsClearOnlyNamedCaffeineCacheAfterReadiness() throws Exception {
        try (RedisFixture fixture = new RedisFixture()) {
            String first = fixture.key("first");
            String second = fixture.key("second");
            String other = fixture.key("other");
            fixture.selected.put(first, "first-value");
            fixture.selected.put(second, "second-value");
            fixture.other.put(other, "other-value");
            fixture.awaitDeliveryReadiness();
            assertEquals(2, fixture.local(fixture.selectedName).size());
            assertEquals("other-value", fixture.other.get(other, String.class));

            Command.CacheTask task = fixture.managerTask().setCacheName(StringValue.of(fixture.selectedName)).build();
            assertTrue(task.hasCacheName());
            assertFalse(task.hasKey(), "Missing key wrapper selects whole-cache clearing");
            fixture.publishAndAwait(task, () -> fixture.local(fixture.selectedName).isEmpty());
            assertNull(fixture.selected.get(first));
            assertNull(fixture.selected.get(second));
            assertEquals("other-value", fixture.other.get(other, String.class));
            assertEquals(Map.of(other, "other-value"), fixture.local(fixture.otherName));
        }
    }

    @Test
    public void cacheEventsClearSelectedCaffeineManagerAfterReadiness() throws Exception {
        try (RedisFixture fixture = new RedisFixture()) {
            String first = fixture.key("first");
            String second = fixture.key("second");
            String other = fixture.key("other");
            String redisKey = fixture.key("redis-isolation");
            byte[] control = "independent-Redis-value".getBytes(StandardCharsets.UTF_8);
            fixture.selected.put(first, "first-value");
            fixture.selected.put(second, "second-value");
            fixture.other.put(other, "other-value");
            assertTrue(assertTimeoutPreemptively(COMMAND_DEADLINE,
                    () -> fixture.raw.stringCommands().set(redisKey.getBytes(StandardCharsets.UTF_8), control)));
            fixture.awaitDeliveryReadiness();
            assertEquals(2, fixture.local(fixture.selectedName).size());
            assertEquals(1, fixture.local(fixture.otherName).size());

            Command.CacheTask task = fixture.managerTask().build();
            assertFalse(task.hasCacheName(), "Missing cache wrapper selects the whole manager");
            assertFalse(task.hasKey());
            fixture.publishAndAwait(task, () -> fixture.local(fixture.selectedName).isEmpty()
                    && fixture.local(fixture.otherName).isEmpty());
            assertNull(fixture.selected.get(first));
            assertNull(fixture.selected.get(second));
            assertNull(fixture.other.get(other));
            assertArrayEquals(control, assertTimeoutPreemptively(COMMAND_DEADLINE,
                    () -> fixture.raw.stringCommands().get(redisKey.getBytes(StandardCharsets.UTF_8))));
        }
    }

    private static void await(String phase, BooleanSupplier condition) {
        log.info("Waiting for {}", phase);
        long deadline = System.nanoTime() + COMMAND_DEADLINE.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                log.info("Observed {}", phase);
                return;
            }
            assertFalse(Thread.currentThread().isInterrupted(), "Interrupted while waiting for " + phase);
            LockSupport.parkNanos(Duration.ofMillis(25).toNanos());
        }
        fail("Deadline exceeded while waiting for " + phase);
    }

    private static class RedisFixture implements AutoCloseable {
        private final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:8.2.2-alpine"))
                .withExposedPorts(6379).withReuse(false)
                .waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofSeconds(30));
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final String prefix = "cache-events:" + UUID.randomUUID() + ":";
        private final String serverName = prefix + "server";
        private final String topic = prefix + "topic";
        private final String selectedName = prefix + "selected-cache";
        private final String otherName = prefix + "other-cache";
        private final List<byte[]> keys = new ArrayList<>();
        private final List<Object> received = new CopyOnWriteArrayList<>();
        private RedisService service;
        private CacheService caches;
        private CacheController controller;
        private LettuceConnectionFactory factory;
        private RedisConnection raw;
        private RedisMessageListenerContainer listener;
        private Disposable observer;
        private Disposable owningSubscription;
        private Cache selected;
        private Cache other;

        private RedisFixture() throws IOException {
            try {
                log.info("Starting private Redis for cache event contract {}", prefix);
                redis.start();
                assertIndependentPing();
                var server = new ServiceConfig.RedisServerConfig();
                server.setType(ServiceConfig.RedisServerConfig.RedisType.SINGLE);
                server.setURI(List.of("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379)));
                server.setPublisher(true);
                server.setSubscriber(true);
                var serviceConfig = new ServiceConfig();
                serviceConfig.getRedisConfig().setRedisServerConfigs(Map.of(serverName, server));
                var config = new CacheConfig().setCaffeineConfig(Map.of(
                        selectedName, new CacheConfig.CaffeineConfig().setMaxSize(16),
                        otherName, new CacheConfig.CaffeineConfig().setMaxSize(16)))
                        .setCacheControllerConfig(new CacheConfig.CacheControllerConfig()
                                .setRedisServerName(serverName).setTopicPattern(topic)
                                .setPublisher(true).setSubscriber(true));
                context.registerBean(CacheConfig.class, () -> config);
                context.registerBean(RedisService.class, () -> service = new RedisService(serviceConfig));
                context.registerBean(CacheService.class);
                context.registerBean("owning-caffeine-manager", CacheManager.class,
                        () -> context.getBean(CacheService.class).getCacheManager(CacheService.CAFFEINE_CACHE_MANAGER_NAME));
                // Constructor subscription must see initialized RedisService and usable caches.
                context.registerBean(CacheController.class, () -> controller = new CacheController(
                        context.getBean(RedisService.class), context.getBean(CacheService.class), config));
                assertTimeoutPreemptively(COMMAND_DEADLINE, context::refresh);
                service = context.getBean(RedisService.class);
                caches = context.getBean(CacheService.class);
                controller = context.getBean(CacheController.class);
                factory = service.getConnectionFactory(serverName);
                listener = service.getMessageListener(serverName);
                assertNotNull(factory);
                assertNotNull(listener);
                assertTrue(listener.isRunning());
                owningSubscription = assertInstanceOf(Disposable.class,
                        ReflectionTestUtils.getField(controller, "cacheSubscriber"));
                assertFalse(owningSubscription.isDisposed());
                raw = assertTimeoutPreemptively(COMMAND_DEADLINE, () -> factory.getConnection());
                assertEquals("PONG", assertTimeoutPreemptively(COMMAND_DEADLINE, () -> raw.ping()));
                selected = caches.getCache(CacheService.CAFFEINE_CACHE_MANAGER_NAME, selectedName);
                other = caches.getCache(CacheService.CAFFEINE_CACHE_MANAGER_NAME, otherName);
                assertNotNull(selected);
                assertNotNull(other);
                observer = assertTimeoutPreemptively(COMMAND_DEADLINE,
                        () -> controller.subscribeMessageSrc(received::add));
                assertNotNull(observer, "Actual message source must create an observer subscription");
                log.info("Owning cache event context ready for {}", prefix);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    close();
                } catch (Throwable cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private void assertIndependentPing() throws IOException {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(redis.getHost(), redis.getMappedPort(6379)), 2000);
                socket.setSoTimeout(2000);
                socket.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                var response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                assertEquals("+PONG", response.readLine(), "Private Redis must be healthy before owning pub/sub setup");
            }
        }

        private String key(String suffix) {
            String key = prefix + suffix;
            keys.add(key.getBytes(StandardCharsets.UTF_8));
            return key;
        }

        private Map<String, String> local(String cacheName) {
            Map<String, String> map = caches.asLocalMap(CacheService.CAFFEINE_CACHE_MANAGER_NAME, cacheName);
            assertNotNull(map);
            return map;
        }

        private Command.CacheTask.Builder managerTask() {
            return Command.CacheTask.newBuilder().setCacheManagerName(
                    StringValue.of(CacheService.CAFFEINE_CACHE_MANAGER_NAME));
        }

        private void awaitDeliveryReadiness() {
            await("actual private Redis pattern subscription", () -> patternCount() > 0);
            Api.HttpApi nonce = Api.HttpApi.newBuilder().setUrl("/cache-readiness/" + UUID.randomUUID())
                    .setMethod("READY").setBody(prefix).build();
            RedisService.RedisMessagePublisher publisher = service.getMessagePublisher(serverName);
            assertNotNull(publisher);
            assertTimeoutPreemptively(COMMAND_DEADLINE, () -> publisher.publish(topic, nonce));
            await("correlated readiness nonce from owning publisher and observer", () -> received(nonce));
            assertObserved(nonce);
        }

        private long patternCount() {
            return assertTimeoutPreemptively(COMMAND_DEADLINE, () -> {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(redis.getHost(), redis.getMappedPort(6379)), 2000);
                    socket.setSoTimeout(2000);
                    socket.getOutputStream().write("*2\r\n$6\r\nPUBSUB\r\n$6\r\nNUMPAT\r\n"
                            .getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    var response = new BufferedReader(new InputStreamReader(
                            socket.getInputStream(), StandardCharsets.UTF_8));
                    String count = response.readLine();
                    assertNotNull(count);
                    assertTrue(count.startsWith(":"), "PUBSUB NUMPAT must return a RESP integer: " + count);
                    return Long.parseLong(count.substring(1));
                }
            });
        }

        private void publishAndAwait(Command.CacheTask task, BooleanSupplier cacheCondition) {
            assertTimeoutPreemptively(COMMAND_DEADLINE, () -> controller.publishCacheInvalidation(task));
            await("exact cache task and its Caffeine effect", () -> received(task) && cacheCondition.getAsBoolean());
            assertObserved(task);
            assertTrue(cacheCondition.getAsBoolean());
        }

        private boolean received(Message message) {
            // The owning controller adds a separate listener for each subscriber; duplicates are allowed.
            return received.stream().anyMatch(Any.pack(message)::equals);
        }

        private void assertObserved(Message expected) {
            Any envelope = received.stream().filter(Any.pack(expected)::equals)
                    .map(value -> assertInstanceOf(Any.class, value)).findFirst().orElseThrow();
            if (expected instanceof Command.CacheTask task) {
                assertTrue(envelope.is(Command.CacheTask.class));
                assertEquals(task, assertDoesNotThrow(() -> envelope.unpack(Command.CacheTask.class)));
            } else if (expected instanceof Api.HttpApi nonce) {
                assertTrue(envelope.is(Api.HttpApi.class));
                assertEquals(nonce, assertDoesNotThrow(() -> envelope.unpack(Api.HttpApi.class)));
            } else {
                fail("Unregistered readiness/event message type: " + expected.getClass());
            }
        }

        @Override
        public void close() {
            log.info("Cleaning private Redis cache event fixture {}", prefix);
            assertAll("independent cache event Redis cleanup",
                    () -> {
                        if (factory == null && service != null) {
                            factory = service.getConnectionFactory(serverName);
                        }
                    },
                    () -> {
                        if (listener == null && service != null) {
                            listener = service.getMessageListener(serverName);
                        }
                    },
                    () -> {
                        if (owningSubscription == null && controller != null) {
                            owningSubscription = (Disposable) ReflectionTestUtils.getField(controller, "cacheSubscriber");
                        }
                    },
                    () -> {
                        if (observer != null) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE, observer::dispose);
                            assertTrue(observer.isDisposed());
                        }
                    },
                    () -> {
                        if (raw != null && !keys.isEmpty()) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE,
                                    () -> raw.keyCommands().del(keys.toArray(new byte[0][])));
                        }
                    },
                    () -> {
                        if (raw != null) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE, raw::close);
                        }
                    },
                    () -> assertTimeoutPreemptively(COMMAND_DEADLINE, context::close),
                    () -> assertFalse(context.isActive()),
                    () -> {
                        if (owningSubscription != null) {
                            assertTrue(owningSubscription.isDisposed(), "Controller must dispose its owning subscription");
                        }
                    },
                    () -> {
                        if (listener != null) {
                            // Observe before fallback: RedisService.destroy does not stop its internal listener.
                            log.info("Owning context closed for {}; listener running before fallback={}, subscription disposed={}",
                                    prefix, listener.isRunning(),
                                    owningSubscription == null ? null : owningSubscription.isDisposed());
                            assertFalse(listener.isRunning(),
                                    "Owning context must stop its real Redis listener before test fallback");
                        }
                    },
                    () -> {
                        if (listener != null) {
                            assertIndependentPing();
                            await("owning pattern removed from healthy Redis before fallback", () -> patternCount() == 0);
                        }
                    },
                    () -> {
                        if (listener != null) {
                            log.info("Explicit test fallback stopping Redis listener for {}", prefix);
                            assertTimeoutPreemptively(COMMAND_DEADLINE, () -> {
                                listener.stop();
                            });
                        }
                    },
                    () -> {
                        if (listener != null) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE, listener::destroy);
                        }
                    },
                    () -> {
                        if (listener != null) {
                            assertFalse(listener.isRunning(), "Explicit listener cleanup must stop the listener");
                        }
                    },
                    () -> {
                        if (factory != null) {
                            assertFalse(factory.isRunning(), "Owning context must stop its real Redis factory");
                        }
                    },
                    () -> {
                        if (factory != null) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE, factory::destroy);
                        }
                    },
                    () -> assertTimeoutPreemptively(Duration.ofSeconds(15), redis::stop),
                    () -> assertFalse(redis.isRunning(), "Private Redis container must stop"));
        }
    }
}
