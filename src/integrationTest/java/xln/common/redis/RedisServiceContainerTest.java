package xln.common.redis;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.InvalidTypeIdException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;
import com.google.protobuf.Any;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.redisson.api.RPermitExpirableSemaphoreReactive;
import org.redisson.api.RedissonReactiveClient;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.SerializationException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import xln.common.config.ServiceConfig;
import xln.common.proto.api.Api;
import xln.common.serializer.GenericJackson2JsonRedisSerializer;
import xln.common.service.RateLimiter;
import xln.common.service.RedisService;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class RedisServiceContainerTest {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RedisServiceContainerTest.class);
    private static final Duration COMMAND_DEADLINE = Duration.ofSeconds(10);

    @Test
    public void owningStringTemplatesShareValuesHashesAndDeleteState() throws Exception {
        try (RedisFixture fixture = new RedisFixture(false)) {
            var sync = fixture.service.getTemplate(fixture.server, String.class);
            var reactive = fixture.service.getReactiveTemplate(fixture.server, String.class);
            assertNotNull(sync);
            assertNotNull(reactive);
            String first = "臺灣 café ☕";
            String second = "更新雪人 ☃";
            exerciseCrud(fixture, sync, reactive, first, second,
                    value -> assertEquals(first, value), value -> assertEquals(second, value),
                    bytes -> assertArrayEquals(utf8(first), bytes),
                    bytes -> assertArrayEquals(utf8(second), bytes));
        }
    }

    @Test
    public void owningJsonTemplatesPreserveValuesHashesAndUpdates() throws Exception {
        try (RedisFixture fixture = new RedisFixture(false)) {
            var sync = fixture.service.getTemplate(fixture.server, Object.class);
            var reactive = fixture.service.getReactiveTemplate(fixture.server, Object.class);
            assertNotNull(sync);
            assertNotNull(reactive);
            var serializer = assertInstanceOf(GenericJackson2JsonRedisSerializer.class, sync.getValueSerializer());
            JsonValue first = jsonValue("first", 7);
            JsonValue second = jsonValue("updated", 19);
            exerciseCrud(fixture, sync, reactive, first, second,
                    value -> assertJsonValue(first, value), value -> assertJsonValue(second, value),
                    bytes -> assertJsonBytes(serializer, first, bytes),
                    bytes -> assertJsonBytes(serializer, second, bytes));
        }
    }

    @Test
    public void owningAnyTemplatesRoundTripPackedValuesAndHashEntries() throws Exception {
        try (RedisFixture fixture = new RedisFixture(false)) {
            // The preexisting sync Any guard requires Any before any sync Object template.
            var sync = fixture.service.getTemplate(fixture.server, Any.class);
            var reactive = fixture.service.getReactiveTemplate(fixture.server, Any.class);
            assertNotNull(sync);
            assertNotNull(reactive);
            Api.HttpApi first = Api.HttpApi.newBuilder().setUrl("/private/first").setMethod("POST")
                    .putHeader("request", fixture.namespace).setBody("第一個 payload").build();
            Api.HttpApi second = Api.HttpApi.newBuilder().setUrl("/private/updated").setMethod("PUT")
                    .putHeader("updated", fixture.namespace).setBody("second payload").build();
            Any packedFirst = Any.pack(first);
            Any packedSecond = Any.pack(second);
            exerciseCrud(fixture, sync, reactive, packedFirst, packedSecond,
                    value -> assertAny(first, value), value -> assertAny(second, value),
                    bytes -> assertArrayEquals(packedFirst.toByteArray(), bytes),
                    bytes -> assertArrayEquals(packedSecond.toByteArray(), bytes));
        }
    }

    @Test
    public void configuredScriptsReturnDeterministicSetAndHashResults() throws Exception {
        try (RedisFixture fixture = new RedisFixture(false)) {
            String sadd = fixture.loadScript("sadd", "saddAndGetSize.lua");
            String hset = fixture.loadScript("hset", "hsetnxAndGetFieldSize.lua");
            String conditional = fixture.loadScript("conditional", "hsetnxIfLenLesser.lua");
            var sync = fixture.service.getTemplate(fixture.server, Object.class);
            var reactive = fixture.service.getReactiveTemplate(fixture.server, Object.class);
            var defaultSerializer = assertInstanceOf(GenericJackson2JsonRedisSerializer.class, sync.getValueSerializer());
            String defaultSyncSet = fixture.key("default-sync-script-set");
            String defaultReactiveSet = fixture.key("default-reactive-script-set");
            String defaultSyncHash = fixture.key("default-sync-script-hash");
            String defaultReactiveHash = fixture.key("default-reactive-script-hash");
            String limitedHash = fixture.key("script-limited-hash");

            log.info("Characterizing historically unsupported default Object-template Lua array results");
            assertArrayResultRejected(() -> call(() ->
                    fixture.service.runScript(sync, sadd, List.of(defaultSyncSet), fixture.namespace)));
            assertArrayResultRejected(() -> fixture.service.runScript(reactive, sadd,
                    List.of(defaultReactiveSet), List.of(fixture.namespace)).single().block(COMMAND_DEADLINE));
            for (String key : List.of(defaultSyncSet, defaultReactiveSet)) {
                assertEquals(1L, call(() -> fixture.raw.setCommands().sCard(utf8(key))));
                assertTrue(call(() -> fixture.raw.setCommands().sIsMember(utf8(key), defaultSerializer.serialize(fixture.namespace))),
                        "The script mutates Redis before the default array reader rejects its result");
            }

            // Numbers remain usable raw hash fields when the Object template JSON-serializes ARGV.
            assertArrayResultRejected(() -> call(() ->
                    fixture.service.runScript(sync, hset, List.of(defaultSyncHash), 101, "default-first")));
            assertArrayResultRejected(() -> fixture.service.runScript(reactive, hset,
                    List.of(defaultReactiveHash), List.of(101, "default-first")).single().block(COMMAND_DEADLINE));
            for (String key : List.of(defaultSyncHash, defaultReactiveHash)) {
                assertEquals(1L, call(() -> fixture.raw.hashCommands().hLen(utf8(key))));
                assertArrayEquals(defaultSerializer.serialize("default-first"), fixture.hashBytes(key, "101"));
                assertEquals("default-first", call(() -> sync.opsForHash().get(key, "101")));
            }

            log.info("Qualifying separately configured service-created CUSTOM plain-JSON reactive Lua results");
            var customSerializer = new GenericJackson2JsonRedisSerializer(JsonMapper.builder().build());
            var customReactive = fixture.service.createTemplate(fixture.server, customSerializer);
            assertNotNull(customReactive);
            String customSet = fixture.key("custom-json-script-set");
            String customHash = fixture.key("custom-json-script-hash");
            assertPair(fixture.service.runScript(customReactive, sadd, List.of(customSet), List.of(fixture.namespace))
                    .single().block(COMMAND_DEADLINE), 1, 1);
            assertPair(fixture.service.runScript(customReactive, sadd, List.of(customSet), List.of(fixture.namespace))
                    .single().block(COMMAND_DEADLINE), 0, 1);
            assertPair(fixture.service.runScript(customReactive, sadd, List.of(customSet), List.of(fixture.namespace + "new"))
                    .single().block(COMMAND_DEADLINE), 1, 2);
            assertEquals(2L, call(() -> fixture.raw.setCommands().sCard(utf8(customSet))));
            for (String member : List.of(fixture.namespace, fixture.namespace + "new")) {
                assertTrue(call(() -> fixture.raw.setCommands().sIsMember(utf8(customSet), customSerializer.serialize(member))));
            }
            assertPair(fixture.service.runScript(customReactive, hset, List.of(customHash), List.of(101, "first"))
                    .single().block(COMMAND_DEADLINE), 1, 1);
            assertPair(fixture.service.runScript(customReactive, hset, List.of(customHash), List.of(101, "ignored"))
                    .single().block(COMMAND_DEADLINE), 0, 1);
            assertEquals("first", customReactive.opsForHash().get(customHash, "101").block(COMMAND_DEADLINE));
            assertArrayEquals(customSerializer.serialize("first"), fixture.hashBytes(customHash, "101"));
            assertEquals(1L, call(() -> fixture.raw.hashCommands().hLen(utf8(customHash))));

            log.info("Qualifying original conditional numeric Lua results through owning DEFAULT templates");
            assertNumber(0, call(() -> fixture.service.runScript(sync, conditional, List.of(limitedHash), 201, "one", 2)));
            assertNumber(1, fixture.service.runScript(reactive, conditional, List.of(limitedHash), List.of(201, "ignored", 2))
                    .single().block(COMMAND_DEADLINE));
            assertNumber(0, fixture.service.runScript(reactive, conditional, List.of(limitedHash), List.of(202, "two", 2))
                    .single().block(COMMAND_DEADLINE));
            assertNumber(2, call(() -> fixture.service.runScript(sync, conditional, List.of(limitedHash), 203, "rejected", 2)));
            assertEquals("one", call(() -> sync.opsForHash().get(limitedHash, "201")));
            assertEquals("two", reactive.opsForHash().get(limitedHash, "202").block(COMMAND_DEADLINE));
            assertNull(call(() -> sync.opsForHash().get(limitedHash, "203")));
            assertEquals(2L, call(() -> sync.opsForHash().size(limitedHash)));
            assertNull(call(() -> fixture.service.runScript(sync, fixture.namespace + "unknown", List.of(defaultSyncSet))));
            assertNull(fixture.service.runScript(reactive, fixture.namespace + "unknown", List.of(defaultSyncSet), List.of()));
        }
    }

    @Test
    public void rateLimiterScriptsPreserveCountsExpiryAndLimits() throws Exception {
        try (RedisFixture fixture = new RedisFixture(false)) {
            RateLimiter limiter = new RateLimiter(fixture.service);
            assertNotNull(fixture.service.getScript("_acquiredCount"));
            assertNotNull(fixture.service.getScript("_releaseCount"));
            long liveMillis = 60_000;
            String counter = fixture.key("counter");
            assertAcquired(counter, 1, limiter.acquireCount(counter, liveMillis, false).block(COMMAND_DEADLINE));
            assertAcquired(counter, 2, limiter.acquireCount(counter, liveMillis, false).block(COMMAND_DEADLINE));
            assertEquals(2L, limiter.getCount(counter).block(COMMAND_DEADLINE));
            assertTtl(liveMillis, limiter.getTtl(counter).block(COMMAND_DEADLINE));
            assertEquals(1L, limiter.releaseCount(counter).block(COMMAND_DEADLINE));
            assertEquals(0L, limiter.releaseCount(counter).block(COMMAND_DEADLINE));
            assertEquals(0L, limiter.getCount(counter).block(COMMAND_DEADLINE));
            assertFalse(fixture.exists(counter), "Releasing zero must remove the counter");
            assertEquals(0L, limiter.releaseCount(counter).block(COMMAND_DEADLINE));
            assertFalse(fixture.exists(counter), "Releasing an absent key must not retain a negative counter");
            assertAcquired(counter, 1, limiter.acquireCount(counter, liveMillis, false).block(COMMAND_DEADLINE));
            assertEquals(1L, limiter.deleteCount(counter).block(COMMAND_DEADLINE));
            assertEquals(0L, limiter.deleteCount(counter).block(COMMAND_DEADLINE));

            String expiring = fixture.key("expiring-counter");
            assertAcquired(expiring, 1, limiter.acquireCount(expiring, 750, false).block(COMMAND_DEADLINE));
            await("short rate-limit key expiry", () -> !fixture.exists(expiring));
            assertEquals(0L, limiter.getCount(expiring).block(COMMAND_DEADLINE));

            String limited = fixture.key("limited");
            String limitedDerived = fixture.registerKey(limited + "::" + liveMillis);
            assertTrue(limiter.limit(limited, liveMillis, 1).block(COMMAND_DEADLINE));
            assertFalse(limiter.limit(limited, liveMillis, 1).block(COMMAND_DEADLINE));
            assertEquals(2L, limiter.getCount(limitedDerived).block(COMMAND_DEADLINE));
            assertTtl(liveMillis, limiter.getTtl(limitedDerived).block(COMMAND_DEADLINE));

            String timed = fixture.key("time-in-key");
            String timedDerived = fixture.registerKey(timed + "::" + liveMillis);
            assertAcquired(timedDerived, 1, limiter.acquireCount(timed, liveMillis, true).block(COMMAND_DEADLINE));
            assertFalse(fixture.exists(timed));
            assertTtl(liveMillis, limiter.getTtl(timedDerived).block(COMMAND_DEADLINE));

            // Keep the next interval boundary remote; no same-minute/day boundary is assumed.
            long interval = Duration.ofDays(365_000).toMillis();
            String localInterval = fixture.key("local-interval");
            assertAcquired(localInterval, 1, limiter.acquireCountInInterval(localInterval, interval).block(COMMAND_DEADLINE));
            assertTtl(interval, limiter.getTtl(localInterval).block(COMMAND_DEADLINE));
            String utcInterval = fixture.key("utc-interval");
            assertAcquired(utcInterval, 1, limiter.acquireCountInInterval(utcInterval, interval, "UTC").block(COMMAND_DEADLINE));
            assertTtl(interval, limiter.getTtl(utcInterval).block(COMMAND_DEADLINE));
        }
    }

    @Test
    public void redissonSemaphoreAcquiresRejectsAndReleasesPrivatePermit() throws Exception {
        try (RedisFixture fixture = new RedisFixture(true)) {
            assertNotNull(fixture.redisson);
            fixture.semaphore = fixture.redisson.getPermitExpirableSemaphore(fixture.key("semaphore"));
            assertTrue(fixture.semaphore.trySetPermits(1).block(COMMAND_DEADLINE));
            String first = fixture.acquirePermit();
            assertNotNull(first);
            assertNull(fixture.acquirePermit(), "An immediate second acquisition must be empty");
            assertTrue(fixture.semaphore.tryRelease(first).block(COMMAND_DEADLINE));
            fixture.permits.remove(first);
            String third = fixture.acquirePermit();
            assertNotNull(third, "Releasing the only permit must allow immediate acquisition");
            assertNotEquals(first, third);
            assertTrue(fixture.semaphore.tryRelease(third).block(COMMAND_DEADLINE));
            fixture.permits.remove(third);
            assertTrue(fixture.semaphore.delete().block(COMMAND_DEADLINE));
        }
    }

    private static <T> void exerciseCrud(RedisFixture fixture, RedisTemplate<String, T> sync,
                                         ReactiveRedisTemplate<String, T> reactive, T first, T second,
                                         Consumer<Object> assertFirst, Consumer<Object> assertSecond,
                                         Consumer<byte[]> assertFirstBytes, Consumer<byte[]> assertSecondBytes) {
        String valueKey = fixture.key("value");
        String hashKey = fixture.key("hash");
        String firstField = fixture.namespace + "first-field";
        String secondField = fixture.namespace + "second-field";
        log.info("Exercising owning sync/reactive value and hash CRUD in {}", fixture.namespace);
        run(() -> sync.opsForValue().set(valueKey, first));
        assertFirst.accept(reactive.opsForValue().get(valueKey).block(COMMAND_DEADLINE));
        assertFirstBytes.accept(fixture.valueBytes(valueKey));
        assertTrue(reactive.opsForValue().set(valueKey, second).block(COMMAND_DEADLINE));
        assertSecond.accept(call(() -> sync.opsForValue().get(valueKey)));
        assertSecondBytes.accept(fixture.valueBytes(valueKey));

        run(() -> sync.opsForHash().put(hashKey, firstField, first));
        assertFirst.accept(reactive.opsForHash().get(hashKey, firstField).block(COMMAND_DEADLINE));
        assertFirstBytes.accept(fixture.hashBytes(hashKey, firstField));
        assertTrue(reactive.opsForHash().put(hashKey, secondField, second).block(COMMAND_DEADLINE));
        assertSecond.accept(call(() -> sync.opsForHash().get(hashKey, secondField)));
        assertSecondBytes.accept(fixture.hashBytes(hashKey, secondField));
        assertEquals(2L, call(() -> sync.opsForHash().size(hashKey)));
        assertEquals(2L, reactive.opsForHash().size(hashKey).block(COMMAND_DEADLINE));
        assertFalse(reactive.opsForHash().put(hashKey, firstField, second).block(COMMAND_DEADLINE),
                "Overwriting an existing hash field must not count as insertion");
        assertSecond.accept(call(() -> sync.opsForHash().get(hashKey, firstField)));
        assertSecondBytes.accept(fixture.hashBytes(hashKey, firstField));
        assertEquals(1L, call(() -> sync.opsForHash().delete(hashKey, firstField)));
        assertNull(reactive.opsForHash().get(hashKey, firstField).block(COMMAND_DEADLINE));
        assertEquals(1L, reactive.opsForHash().remove(hashKey, secondField).block(COMMAND_DEADLINE));
        assertNull(call(() -> sync.opsForHash().get(hashKey, secondField)));
        assertEquals(0L, call(() -> sync.opsForHash().size(hashKey)));
        assertFalse(fixture.exists(hashKey));

        assertEquals(1L, reactive.delete(valueKey).block(COMMAND_DEADLINE));
        assertFalse(fixture.exists(valueKey), "Prove raw absence before the owning missing-value read");
        if (first instanceof Any) {
            log.info("Characterizing historical Any missing sync VALUE read; hash absence remains supported");
            assertThrows(NullPointerException.class, () -> call(() -> sync.opsForValue().get(valueKey)));
        } else {
            assertNull(call(() -> sync.opsForValue().get(valueKey)));
        }
        assertTrue(reactive.opsForValue().set(valueKey, first).block(COMMAND_DEADLINE));
        assertTrue(call(() -> sync.delete(valueKey)));
        assertFalse(fixture.exists(valueKey));
        assertNull(reactive.opsForValue().get(valueKey).block(COMMAND_DEADLINE));
        assertFalse(fixture.exists(valueKey));
    }

    @JsonPropertyOrder({"label", "count", "items", "entries", "nullable"})
    public static class JsonValue {
        public String label;
        public int count;
        public ArrayList<JsonLeaf> items;
        public LinkedHashMap<String, JsonLeaf> entries;
        public String nullable;
    }

    @JsonPropertyOrder({"label", "count"})
    public static class JsonLeaf {
        public String label;
        public int count;
    }

    private static JsonValue jsonValue(String label, int count) {
        JsonLeaf leaf = new JsonLeaf();
        leaf.label = label + "-nested";
        leaf.count = count + 1;
        JsonValue value = new JsonValue();
        value.label = label;
        value.count = count;
        value.items = new ArrayList<>(List.of(leaf));
        value.entries = new LinkedHashMap<>();
        value.entries.put("nested", leaf);
        return value;
    }

    private static void assertJsonValue(JsonValue expected, Object restored) {
        JsonValue actual = assertInstanceOf(JsonValue.class, restored);
        assertEquals(expected.label, actual.label);
        assertEquals(expected.count, actual.count);
        assertNull(actual.nullable);
        assertEquals(ArrayList.class, actual.items.getClass());
        assertEquals(LinkedHashMap.class, actual.entries.getClass());
        assertEquals(1, actual.items.size());
        assertEquals(Set.of("nested"), actual.entries.keySet());
        for (Object restoredLeaf : List.of(actual.items.get(0), actual.entries.get("nested"))) {
            JsonLeaf leaf = assertInstanceOf(JsonLeaf.class, restoredLeaf);
            assertEquals(expected.label + "-nested", leaf.label);
            assertEquals(expected.count + 1, leaf.count);
        }
    }

    private static void assertJsonBytes(GenericJackson2JsonRedisSerializer serializer, JsonValue expected, byte[] bytes) {
        assertArrayEquals(serializer.serialize(expected), bytes, "Raw storage must match the owning V1 serializer");
        JsonNode json = assertDoesNotThrow(() -> JsonMapper.builder().build().readTree(bytes));
        assertEquals(JsonValue.class.getName(), json.path("@class").asText());
        assertEquals("java.util.ArrayList", json.path("items").get(0).asText());
        assertEquals("java.util.LinkedHashMap", json.path("entries").path("@class").asText());
        assertEquals(JsonLeaf.class.getName(), json.path("items").get(1).get(0).path("@class").asText());
        assertEquals(JsonLeaf.class.getName(), json.path("entries").path("nested").path("@class").asText());
        assertTrue(json.has("nullable"));
        assertTrue(json.path("nullable").isNull());
    }

    private static void assertAny(Api.HttpApi expected, Object restored) {
        Any any = assertInstanceOf(Any.class, restored);
        assertEquals("type.googleapis.com/xln.common.proto.api.HttpApi", any.getTypeUrl());
        Api.HttpApi actual = assertDoesNotThrow(() -> any.unpack(Api.HttpApi.class));
        assertEquals(expected.getUrl(), actual.getUrl());
        assertEquals(expected.getMethod(), actual.getMethod());
        assertEquals(expected.getHeaderMap(), actual.getHeaderMap());
        assertEquals(expected.getBody(), actual.getBody());
        assertEquals(expected, actual);
    }

    private static void assertPair(Object value, long added, long size) {
        List<?> pair = assertInstanceOf(List.class, value, "Custom plain-JSON reactive reader must return the original Lua numeric pair");
        assertEquals(2, pair.size());
        assertNumber(added, pair.get(0));
        assertNumber(size, pair.get(1));
    }

    private static void assertArrayResultRejected(Executable command) {
        SerializationException failure = assertThrows(SerializationException.class, command);
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof InvalidTypeIdException) {
                return;
            }
            if (cause instanceof MismatchedInputException && cause.getMessage() != null
                    && cause.getMessage().contains("type id")) {
                return;
            }
        }
        fail("Default Lua array rejection must retain its Jackson type-metadata cause", failure);
    }

    private static void assertNumber(long expected, Object actual) {
        assertEquals(expected, assertInstanceOf(Number.class, actual).longValue());
    }

    private static void assertAcquired(String key, long count, RateLimiter.AcquiredInfo acquired) {
        assertNotNull(acquired);
        assertEquals(key, acquired.getKey());
        assertEquals(count, acquired.getCount());
    }

    private static void assertTtl(long requestedMillis, Long actualMillis) {
        assertNotNull(actualMillis);
        assertTrue(actualMillis > 0 && actualMillis <= requestedMillis,
                () -> "Expected positive bounded TTL <= " + requestedMillis + "ms, got " + actualMillis);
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

    private static void await(String description, BooleanSupplier condition) {
        log.info("Waiting with deadline for {}", description);
        long deadline = System.nanoTime() + COMMAND_DEADLINE.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Deadline exceeded: " + description);
            assertFalse(Thread.currentThread().isInterrupted(), "Interrupted while waiting: " + description);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        }
        log.info("Observed {}", description);
    }

    private static class RedisFixture implements AutoCloseable {
        private final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:8.2.2-alpine"))
                .withExposedPorts(6379).withReuse(false)
                .waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofSeconds(30));
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final String namespace = "redis-service:" + UUID.randomUUID() + ":";
        private final String server = namespace + "server";
        private final Set<String> keys = new LinkedHashSet<>();
        private final Set<String> permits = new LinkedHashSet<>();
        private final boolean useRedisson;
        private RedisService service;
        private LettuceConnectionFactory factory;
        private RedisConnection raw;
        private RedissonReactiveClient redisson;
        private RPermitExpirableSemaphoreReactive semaphore;

        private RedisFixture(boolean useRedisson) throws IOException {
            this.useRedisson = useRedisson;
            try {
                log.info("Starting private Redis container for {}", namespace);
                redis.start();
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(redis.getHost(), redis.getMappedPort(6379)), 2000);
                    socket.setSoTimeout(2000);
                    socket.getOutputStream().write(utf8("*1\r\n$4\r\nPING\r\n"));
                    socket.getOutputStream().flush();
                    var response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    assertEquals("+PONG", response.readLine(), "Private Redis must be healthy before owning bean initialization");
                }
                log.info("Independent Redis PING passed; initializing narrow owning context for {}", namespace);
                var serverConfig = new ServiceConfig.RedisServerConfig();
                serverConfig.setType(ServiceConfig.RedisServerConfig.RedisType.SINGLE);
                serverConfig.setURI(List.of("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379)));
                serverConfig.setUseRedisson(useRedisson);
                var config = new ServiceConfig();
                config.getRedisConfig().setRedisServerConfigs(Map.of(server, serverConfig));
                config.getRedisConfig().setRateLimitServer(server);
                service = new RedisService(config);
                context.registerBean(RedisService.class, () -> service);
                run(context::refresh);
                assertSame(service, context.getBean(RedisService.class));
                factory = service.getConnectionFactory(server);
                assertNotNull(factory);
                if (useRedisson) {
                    redisson = service.getRedisson(server);
                    assertNotNull(redisson);
                    assertFalse(redisson.isShutdown());
                }
                raw = call(factory::getConnection);
                assertEquals("PONG", call(raw::ping));
                log.info("Owning factory PING passed for {}", namespace);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    close();
                } catch (Throwable cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private String key(String suffix) {
            return registerKey(namespace + suffix);
        }

        private String registerKey(String key) {
            keys.add(key);
            return key;
        }

        private String loadScript(String suffix, String file) {
            String name = namespace + suffix;
            assertNotNull(service.loadScript(name, "META-INF/script/" + file));
            assertNotNull(service.getScript(name));
            return name;
        }

        private boolean exists(String key) {
            return Boolean.TRUE.equals(call(() -> raw.keyCommands().exists(utf8(key))));
        }

        private byte[] valueBytes(String key) {
            return call(() -> raw.stringCommands().get(utf8(key)));
        }

        private byte[] hashBytes(String key, String field) {
            return call(() -> raw.hashCommands().hGet(utf8(key), utf8(field)));
        }

        private String acquirePermit() {
            String token = semaphore.tryAcquire(0, 60, TimeUnit.SECONDS).block(COMMAND_DEADLINE);
            if (token != null) {
                permits.add(token);
            }
            return token;
        }

        @Override
        public void close() {
            log.info("Attempting all private Redis cleanup actions for {}", namespace);
            List<Executable> cleanup = new ArrayList<>();
            // Recover references even if setup failed after the service created resources.
            cleanup.add(() -> {
                if (service != null) {
                    if (factory == null) {
                        factory = service.getConnectionFactory(server);
                    }
                    if (useRedisson && redisson == null && service.containsServer(server)) {
                        redisson = service.getRedisson(server);
                    }
                }
            });
            for (String token : permits) {
                cleanup.add(() -> semaphore.tryRelease(token).block(COMMAND_DEADLINE));
            }
            cleanup.add(() -> {
                if (semaphore != null) {
                    semaphore.delete().block(COMMAND_DEADLINE);
                }
            });
            cleanup.add(() -> {
                if (raw != null && !keys.isEmpty()) {
                    run(() -> raw.keyCommands().del(keys.stream().map(RedisServiceContainerTest::utf8).toArray(byte[][]::new)));
                }
            });
            cleanup.add(() -> {
                if (raw != null) {
                    run(raw::close);
                }
            });
            cleanup.add(() -> run(context::close));
            cleanup.add(() -> assertFalse(context.isActive()));
            cleanup.add(() -> {
                if (factory != null) {
                    assertFalse(factory.isRunning(), "Context must stop the actual owning Lettuce factory before fallback");
                }
            });
            cleanup.add(() -> {
                if (redisson != null) {
                    assertTrue(redisson.isShutdown(), "Context must shut down its actual Redisson client before fallback");
                }
            });
            cleanup.add(() -> {
                if (redisson != null && !redisson.isShutdown()) {
                    run(redisson::shutdown);
                }
            });
            cleanup.add(() -> {
                if (factory != null) {
                    run(factory::destroy);
                }
            });
            cleanup.add(() -> assertTimeoutPreemptively(Duration.ofSeconds(15), redis::stop));
            cleanup.add(() -> assertFalse(redis.isRunning(), "The private Redis container must be stopped"));
            assertAll("independent owning Redis cleanup", cleanup);
        }
    }
}
