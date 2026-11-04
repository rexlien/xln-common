package xln.common.redis;

import com.google.protobuf.Any;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.cache.support.NullValue;
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import xln.common.config.ServiceConfig;
import xln.common.proto.api.Api;
import xln.common.serializer.GenericJackson2JsonRedisSerializer;
import xln.common.serializer.GenericJackson2JsonRedisSerializerV2;
import xln.common.serializer.GenericJacksonRedisSerializerTest.NestedValue;
import xln.common.serializer.GenericJacksonRedisSerializerTest.SampleValue;
import xln.common.service.RedisService;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 90, unit = TimeUnit.SECONDS)
public class RedisHistoricalPersistenceContainerTest {

    private static final Duration COMMAND_DEADLINE = Duration.ofSeconds(10);
    private static final String BASELINE = "/xln/common/serializer/boot2-baseline/";
    private static final String EXTENDED = "/xln/common/serializer/boot2-extended-baseline/";
    private static final String FIELD = "value";

    @Test
    public void owningObjectTemplatesReadHistoricalJsonValuesAndHashes() throws Exception {
        try (RedisFixture fixture = new RedisFixture()) {
            var sync = fixture.service.getTemplate("fixture", Object.class);
            var reactive = fixture.service.getReactiveTemplate("fixture", Object.class);
            assertNotNull(sync);
            assertNotNull(reactive);

            assertReads(fixture, fixture.seed("v1-default-dto.json", resource(BASELINE + "v1-default-dto.json")),
                    sync, reactive, RedisHistoricalPersistenceContainerTest::assertSample);
            assertReads(fixture, fixture.seed("v1-nested.json", resource(BASELINE + "v1-nested.json")),
                    sync, reactive, RedisHistoricalPersistenceContainerTest::assertNested);
            assertReads(fixture, fixture.seed("v1-default-null-value.json", resource(BASELINE + "v1-default-null-value.json")),
                    sync, reactive, value -> assertInstanceOf(NullValue.class, value));
            assertReads(fixture, fixture.seed("v1-string.json", resource(BASELINE + "v1-string.json")),
                    sync, reactive, value -> assertEquals("synthetic-value", value));
        }
    }

    @Test
    public void serviceCreatedTemplatesReadHistoricalTypedAndCustomJson() throws Exception {
        try (RedisFixture fixture = new RedisFixture()) {
            for (String variant : List.of("v1", "v2")) {
                RedisSerializer<Object> serializer = variant.equals("v1")
                        ? new GenericJackson2JsonRedisSerializer("java_class")
                        : new GenericJackson2JsonRedisSerializerV2("java_class");
                var template = fixture.service.createTemplate("fixture", serializer);
                assertNotNull(template);
                String dto = variant + "-custom-dto.json";
                assertReactiveReads(fixture, fixture.seed(dto, resource(BASELINE + dto)), template,
                        RedisHistoricalPersistenceContainerTest::assertSample);
                String nullValue = variant + "-custom-null-value.json";
                assertReactiveReads(fixture, fixture.seed(nullValue, resource(BASELINE + nullValue)), template,
                        value -> assertInstanceOf(NullValue.class, value));
            }

            var v2 = new GenericJackson2JsonRedisSerializerV2();
            var samples = fixture.service.createTemplate("fixture", new RedisSerializer<SampleValue>() {
                @Override
                public byte[] serialize(SampleValue value) {
                    return v2.serialize(value);
                }

                @Override
                public SampleValue deserialize(byte[] bytes) {
                    return v2.deserialize(bytes, SampleValue.class);
                }
            });
            var nested = fixture.service.createTemplate("fixture", new RedisSerializer<NestedValue>() {
                @Override
                public byte[] serialize(NestedValue value) {
                    return v2.serialize(value);
                }

                @Override
                public NestedValue deserialize(byte[] bytes) {
                    return v2.deserialize(bytes, NestedValue.class);
                }
            });
            assertNotNull(samples);
            assertNotNull(nested);
            assertReactiveReads(fixture, fixture.seed("v2-default-dto.json", resource(BASELINE + "v2-default-dto.json")),
                    samples, RedisHistoricalPersistenceContainerTest::assertSample);
            assertReactiveReads(fixture, fixture.seed("v2-nested.json", resource(BASELINE + "v2-nested.json")),
                    nested, RedisHistoricalPersistenceContainerTest::assertNested);
        }
    }

    @Test
    public void owningJsonTemplatesUpdateHistoricalValuesAndHashesWithStableEncodingAndTtl() throws Exception {
        try (RedisFixture fixture = new RedisFixture()) {
            var sync = fixture.service.getTemplate("fixture", Object.class);
            var reactive = fixture.service.getReactiveTemplate("fixture", Object.class);
            assertNotNull(sync);
            assertNotNull(reactive);
            Seed seed = fixture.seed("update-default", resource(BASELINE + "v1-default-dto.json"));
            assertReads(fixture, seed, sync, reactive, RedisHistoricalPersistenceContainerTest::assertSample);

            SampleValue updated = new SampleValue();
            updated.label = "updated";
            updated.count = 19;
            Duration ttl = Duration.ofMinutes(1);
            byte[] expected = ("{\"@class\":\"" + SampleValue.class.getName()
                    + "\",\"label\":\"updated\",\"count\":19}").getBytes(StandardCharsets.UTF_8);

            assertTimeoutPreemptively(COMMAND_DEADLINE, () -> {
                sync.opsForValue().set(seed.key(), updated, ttl);
                sync.opsForHash().put(seed.hashKey(), FIELD, updated);
                assertEquals(1L, sync.opsForHash().size(seed.hashKey()),
                        "Updating an existing hash field must not add another field");
            });
            fixture.assertRawUnchanged(new Seed(seed.key(), seed.hashKey(), expected));
            long syncRemaining = assertTimeoutPreemptively(COMMAND_DEADLINE,
                    () -> fixture.raw.keyCommands().pTtl(seed.key().getBytes(StandardCharsets.UTF_8)));
            assertTrue(syncRemaining > 0 && syncRemaining <= ttl.toMillis(),
                    "The synchronous write must retain its bounded TTL before reactive rewrites");
            assertUpdatedSample(reactive.opsForValue().get(seed.key()).block(COMMAND_DEADLINE));
            assertUpdatedSample(reactive.opsForHash().get(seed.hashKey(), FIELD).block(COMMAND_DEADLINE));
            assertTrue(reactive.opsForValue().set(seed.key(), updated, ttl).block(COMMAND_DEADLINE));
            assertFalse(reactive.opsForHash().put(seed.hashKey(), FIELD, updated).block(COMMAND_DEADLINE));
            assertTimeoutPreemptively(COMMAND_DEADLINE, () -> {
                assertUpdatedSample(sync.opsForValue().get(seed.key()));
                assertUpdatedSample(sync.opsForHash().get(seed.hashKey(), FIELD));
            });
            fixture.assertRawUnchanged(new Seed(seed.key(), seed.hashKey(), expected));
            long remaining = assertTimeoutPreemptively(COMMAND_DEADLINE,
                    () -> fixture.raw.keyCommands().pTtl(seed.key().getBytes(StandardCharsets.UTF_8)));
            assertTrue(remaining > 0 && remaining <= ttl.toMillis(), "The updated key must retain its bounded TTL");
            // Duration.ZERO means persistent on this Spring Data path; use an explicit past expiry.
            assertTrue(reactive.expireAt(seed.key(), Instant.EPOCH).block(COMMAND_DEADLINE));
            assertNull(reactive.opsForValue().get(seed.key()).block(COMMAND_DEADLINE));
        }
    }

    @Test
    public void serviceCreatedTemplatesUpdateHistoricalCustomMetadataAndPreserveExpiry() throws Exception {
        try (RedisFixture fixture = new RedisFixture()) {
            for (String variant : List.of("v1", "v2")) {
                RedisSerializer<Object> serializer = variant.equals("v1")
                        ? new GenericJackson2JsonRedisSerializer("java_class")
                        : new GenericJackson2JsonRedisSerializerV2("java_class");
                var template = fixture.service.createTemplate("fixture", serializer);
                assertNotNull(template);
                Seed seed = fixture.seed(variant + "-update-custom", resource(BASELINE + variant + "-custom-dto.json"));
                assertReactiveReads(fixture, seed, template, RedisHistoricalPersistenceContainerTest::assertSample);
                SampleValue updated = new SampleValue();
                updated.label = "updated";
                updated.count = 19;
                Duration ttl = Duration.ofMinutes(1);
                assertTrue(template.opsForValue().set(seed.key(), updated, ttl).block(COMMAND_DEADLINE));
                assertFalse(template.opsForHash().put(seed.hashKey(), FIELD, updated).block(COMMAND_DEADLINE));
                assertUpdatedSample(template.opsForValue().get(seed.key()).block(COMMAND_DEADLINE));
                assertUpdatedSample(template.opsForHash().get(seed.hashKey(), FIELD).block(COMMAND_DEADLINE));
                byte[] expected = ("{\"java_class\":\"" + SampleValue.class.getName()
                        + "\",\"label\":\"updated\",\"count\":19}").getBytes(StandardCharsets.UTF_8);
                fixture.assertRawUnchanged(new Seed(seed.key(), seed.hashKey(), expected));
                long remaining = assertTimeoutPreemptively(COMMAND_DEADLINE,
                        () -> fixture.raw.keyCommands().pTtl(seed.key().getBytes(StandardCharsets.UTF_8)));
                assertTrue(remaining > 0 && remaining <= ttl.toMillis(), "Custom templates must preserve the requested TTL");
                assertTrue(template.expireAt(seed.key(), Instant.EPOCH).block(COMMAND_DEADLINE));
                assertNull(template.opsForValue().get(seed.key()).block(COMMAND_DEADLINE));
            }
        }
    }

    @Test
    public void owningAnyTemplatesReadHistoricalProtobufBinaryValuesAndHashes() throws Exception {
        byte[] bytes = resource(EXTENDED + "protobuf-any.bin");
        assertEquals("4643c7b53506732f9112b8545c30af7f05003e3f46ecdd68349539b2c83a09eb",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        try (RedisFixture fixture = new RedisFixture()) {
            // Keep this fresh context separate from object-template access: its old initialization guard is unrelated.
            var sync = fixture.service.getTemplate("fixture", Any.class);
            var reactive = fixture.service.getReactiveTemplate("fixture", Any.class);
            assertNotNull(sync);
            assertNotNull(reactive);
            assertReads(fixture, fixture.seed("protobuf-any.bin", bytes), sync, reactive,
                    RedisHistoricalPersistenceContainerTest::assertAny);
        }
    }

    private static void assertReads(RedisFixture fixture, Seed seed, RedisTemplate<String, ?> sync,
                                    ReactiveRedisTemplate<String, ?> reactive, Consumer<Object> assertion) {
        assertTimeoutPreemptively(COMMAND_DEADLINE, () -> {
            assertion.accept(sync.opsForValue().get(seed.key()));
            assertion.accept(sync.opsForHash().get(seed.hashKey(), FIELD));
        });
        assertReactiveReads(fixture, seed, reactive, assertion);
    }

    private static void assertReactiveReads(RedisFixture fixture, Seed seed, ReactiveRedisTemplate<String, ?> template,
                                            Consumer<Object> assertion) {
        assertion.accept(template.opsForValue().get(seed.key()).block(COMMAND_DEADLINE));
        assertion.accept(template.opsForHash().get(seed.hashKey(), FIELD).block(COMMAND_DEADLINE));
        fixture.assertRawUnchanged(seed);
    }

    private static void assertSample(Object restored) {
        SampleValue value = assertInstanceOf(SampleValue.class, restored);
        assertEquals("synthetic", value.label);
        assertEquals(7, value.count);
    }

    private static void assertUpdatedSample(Object restored) {
        SampleValue value = assertInstanceOf(SampleValue.class, restored);
        assertEquals("updated", value.label);
        assertEquals(19, value.count);
    }

    private static void assertNested(Object restored) {
        NestedValue value = assertInstanceOf(NestedValue.class, restored);
        assertNotNull(value.items);
        assertNotNull(value.entries);
        assertEquals(1, value.items.size());
        assertEquals(1, value.entries.size());
        assertSample(value.items.get(0));
        assertSample(value.entries.get("sample"));
    }

    private static void assertAny(Object restored) {
        Any value = assertInstanceOf(Any.class, restored);
        assertEquals("type.googleapis.com/xln.common.proto.api.HttpApi", value.getTypeUrl());
        Api.HttpApi expected = Api.HttpApi.newBuilder().setUrl("/historical").setMethod("POST")
                .putHeader("fixture", "registered").setBody("synthetic-payload").build();
        assertEquals(expected, assertDoesNotThrow(() -> value.unpack(Api.HttpApi.class)));
    }

    private static byte[] resource(String path) throws IOException {
        try (var input = RedisHistoricalPersistenceContainerTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "Missing immutable fixture: " + path);
            return input.readAllBytes();
        }
    }

    private record Seed(String key, String hashKey, byte[] bytes) { }

    private static class RedisFixture implements AutoCloseable {
        private final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:8.2.2-alpine"))
                .withExposedPorts(6379).withReuse(false)
                .waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofSeconds(30));
        private final GenericApplicationContext context = new GenericApplicationContext();
        private final String prefix = "historical:" + UUID.randomUUID() + ":";
        private final List<byte[]> keys = new ArrayList<>();
        private RedisService service;
        private LettuceConnectionFactory factory;
        private RedisConnection raw;

        private RedisFixture() throws IOException {
            try {
                redis.start();
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(redis.getHost(), redis.getMappedPort(6379)), 2000);
                    socket.setSoTimeout(2000);
                    socket.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    var response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    assertEquals("+PONG", response.readLine(), "The isolated server must be healthy before owning reads");
                }
                var server = new ServiceConfig.RedisServerConfig();
                server.setType(ServiceConfig.RedisServerConfig.RedisType.SINGLE);
                server.setURI(List.of("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379)));
                var config = new ServiceConfig();
                config.getRedisConfig().setRedisServerConfigs(Map.of("fixture", server));
                context.registerBean(CommonAnnotationBeanPostProcessor.class);
                context.registerBean(RedisService.class, () -> new RedisService(config));
                context.refresh();
                service = context.getBean(RedisService.class);
                factory = service.getConnectionFactory("fixture");
                assertNotNull(factory);
                raw = assertTimeoutPreemptively(COMMAND_DEADLINE, () -> factory.getConnection());
                assertEquals("PONG", assertTimeoutPreemptively(COMMAND_DEADLINE, () -> raw.ping()));
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    close();
                } catch (Throwable cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private Seed seed(String name, byte[] bytes) {
            Seed seed = new Seed(prefix + name, prefix + "hash:" + name, bytes);
            byte[] key = seed.key().getBytes(StandardCharsets.UTF_8);
            byte[] hash = seed.hashKey().getBytes(StandardCharsets.UTF_8);
            keys.add(key);
            keys.add(hash);
            assertTimeoutPreemptively(COMMAND_DEADLINE, () -> {
                assertTrue(raw.stringCommands().set(key, bytes));
                assertTrue(raw.hashCommands().hSet(hash, FIELD.getBytes(StandardCharsets.UTF_8), bytes));
            });
            assertRawUnchanged(seed);
            return seed;
        }

        private void assertRawUnchanged(Seed seed) {
            assertTimeoutPreemptively(COMMAND_DEADLINE, () -> {
                assertArrayEquals(seed.bytes(), raw.stringCommands().get(seed.key().getBytes(StandardCharsets.UTF_8)));
                assertArrayEquals(seed.bytes(), raw.hashCommands().hGet(seed.hashKey().getBytes(StandardCharsets.UTF_8),
                        FIELD.getBytes(StandardCharsets.UTF_8)));
            });
        }

        @Override
        public void close() {
            assertAll("independent historical Redis cleanup",
                    () -> {
                        if (raw != null && !keys.isEmpty()) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE, () -> {
                                raw.keyCommands().del(keys.toArray(new byte[0][]));
                            });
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
                        if (factory != null) {
                            assertFalse(factory.isRunning(), "The owning context must stop its real Redis factory");
                        }
                    },
                    () -> {
                        if (factory != null) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE, factory::destroy);
                        }
                    },
                    () -> assertTimeoutPreemptively(Duration.ofSeconds(15), redis::stop),
                    () -> assertFalse(redis.isRunning(), "The private Redis container must be stopped"));
        }
    }
}
