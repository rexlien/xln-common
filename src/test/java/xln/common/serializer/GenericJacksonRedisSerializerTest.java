package xln.common.serializer;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.kotlin.KotlinModule;
import tools.jackson.module.scala.DefaultScalaModule;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.cache.support.NullValue;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Pure serializer characterization: no application context, client or endpoint. */
@Slf4j
public class GenericJacksonRedisSerializerTest {

    @Test
    public void v1NullAndEmptyInputs() {
        GenericJackson2JsonRedisSerializer serializer = new GenericJackson2JsonRedisSerializer();
        assertNullAndEmpty(serializer);
        assertNull(serializer.deserialize(null, SampleValue.class));
        assertNull(serializer.deserialize(new byte[0], SampleValue.class));
    }

    @Test
    public void v2NullAndEmptyInputs() {
        GenericJackson2JsonRedisSerializerV2 serializer = new GenericJackson2JsonRedisSerializerV2();
        assertNullAndEmpty(serializer);
        assertNull(serializer.deserialize(null, SampleValue.class));
        assertNull(serializer.deserialize(new byte[0], SampleValue.class));
    }

    @Test
    public void bothVariantsRoundTripStrings() {
        assertString(new GenericJackson2JsonRedisSerializer());
        assertString(new GenericJackson2JsonRedisSerializerV2());
    }

    @Test
    public void v1DefaultDtoRetainsTypeAndIgnoresUnknownFields() {
        GenericJackson2JsonRedisSerializer serializer = new GenericJackson2JsonRedisSerializer();
        byte[] bytes = serializer.serialize(sample());
        assertTrue(json(bytes).contains("\"@class\":\"" + SampleValue.class.getName() + "\""));
        assertSample(serializer.deserialize(bytes));
        assertSample(serializer.deserialize(withUnknownField(bytes)));
        assertSample(serializer.deserialize(withUnknownField(bytes), SampleValue.class));
    }

    @Test
    public void v2DefaultDtoRequiresAnExplicitReadType() {
        GenericJackson2JsonRedisSerializerV2 serializer = new GenericJackson2JsonRedisSerializerV2();
        byte[] bytes = serializer.serialize(sample());
        assertEquals("{\"label\":\"synthetic\",\"count\":7}", json(bytes));
        assertSample(serializer.deserialize(bytes, SampleValue.class));
        assertSample(serializer.deserialize(withUnknownField(bytes), SampleValue.class));
        try {
            serializer.deserialize(bytes);
            fail("V2 default Object read requires a type id absent from its concrete DTO output");
        } catch (SerializationException expected) {
            assertTrue(expected.getCause() instanceof tools.jackson.databind.exc.InvalidTypeIdException);
        }
    }

    @Test
    public void bothVariantsSupportCustomTypeProperty() {
        GenericJackson2JsonRedisSerializer v1 = new GenericJackson2JsonRedisSerializer("java_class");
        GenericJackson2JsonRedisSerializerV2 v2 = new GenericJackson2JsonRedisSerializerV2("java_class");
        for (RedisSerializer<Object> serializer : Arrays.<RedisSerializer<Object>>asList(v1, v2)) {
            byte[] bytes = serializer.serialize(sample());
            assertTrue(json(bytes).contains("\"java_class\":\"" + SampleValue.class.getName() + "\""));
            assertSample(serializer.deserialize(bytes));
            assertSample(serializer.deserialize(withUnknownField(bytes)));
        }
    }

    @Test
    public void bothVariantsPreserveNullValueMetadata() {
        assertNullValue(new GenericJackson2JsonRedisSerializer(), "@class");
        assertNullValue(new GenericJackson2JsonRedisSerializerV2(), "@class");
        assertNullValue(new GenericJackson2JsonRedisSerializer("java_class"), "java_class");
        assertNullValue(new GenericJackson2JsonRedisSerializerV2("java_class"), "java_class");
    }

    @Test
    public void v1NestedCollectionsCarryContainerMetadata() {
        GenericJackson2JsonRedisSerializer serializer = new GenericJackson2JsonRedisSerializer();
        byte[] bytes = serializer.serialize(nested());
        assertTrue(json(bytes).contains("java.util.ArrayList"));
        assertTrue(json(bytes).contains("java.util.LinkedHashMap"));
        assertNested(serializer.deserialize(bytes));
    }

    @Test
    public void v2NestedCollectionsOmitContainerMetadataAndSupportTypedReads() {
        GenericJackson2JsonRedisSerializerV2 serializer = new GenericJackson2JsonRedisSerializerV2();
        byte[] bytes = serializer.serialize(nested());
        assertFalse(json(bytes).contains("java.util.ArrayList"));
        assertFalse(json(bytes).contains("java.util.LinkedHashMap"));
        assertNested(serializer.deserialize(bytes, NestedValue.class));
    }

    @Test
    public void v1ReadsImmutableHistoricalFixtures() {
        GenericJackson2JsonRedisSerializer serializer = new GenericJackson2JsonRedisSerializer();
        GenericJackson2JsonRedisSerializer custom = new GenericJackson2JsonRedisSerializer("java_class");
        assertSample(serializer.deserialize(fixture("v1-default-dto.json")));
        assertSample(serializer.deserialize(withUnknownField(fixture("v1-default-dto.json"))));
        assertSample(custom.deserialize(fixture("v1-custom-dto.json")));
        assertSample(custom.deserialize(withUnknownField(fixture("v1-custom-dto.json"))));
        assertNested(serializer.deserialize(fixture("v1-nested.json")));
        assertTrue(serializer.deserialize(fixture("v1-default-null-value.json")) instanceof NullValue);
        assertTrue(custom.deserialize(fixture("v1-custom-null-value.json")) instanceof NullValue);
        assertEquals("synthetic-value", serializer.deserialize(fixture("v1-string.json")));
    }

    @Test
    public void v2ReadsImmutableHistoricalFixturesWithSupportedReadTypes() {
        GenericJackson2JsonRedisSerializerV2 serializer = new GenericJackson2JsonRedisSerializerV2();
        GenericJackson2JsonRedisSerializerV2 custom = new GenericJackson2JsonRedisSerializerV2("java_class");
        assertSample(serializer.deserialize(fixture("v2-default-dto.json"), SampleValue.class));
        assertSample(serializer.deserialize(withUnknownField(fixture("v2-default-dto.json")), SampleValue.class));
        assertSample(custom.deserialize(fixture("v2-custom-dto.json")));
        assertSample(custom.deserialize(withUnknownField(fixture("v2-custom-dto.json"))));
        assertNested(serializer.deserialize(fixture("v2-nested.json"), NestedValue.class));
        assertTrue(serializer.deserialize(fixture("v2-default-null-value.json")) instanceof NullValue);
        assertTrue(custom.deserialize(fixture("v2-custom-null-value.json")) instanceof NullValue);
        assertEquals("synthetic-value", serializer.deserialize(fixture("v2-string.json")));
    }

    /** Compares current output with frozen bytes; never writes or regenerates fixture resources. */
    @Test
    public void currentOutputMatchesHistoricalBytesAndReportsActualRuntimeVersions() {
        log.info("SERIALIZER_PRODUCER jackson-core={} jackson-databind={} jackson-annotations={} jackson-module-kotlin={} jackson-module-scala={} spring-data-redis={} spring-context={}",
                new JsonFactory().version(), JsonMapper.builder().build().version(),
                JsonPropertyOrder.class.getPackage().getImplementationVersion(),
                new KotlinModule.Builder().build().version(), new DefaultScalaModule().version(),
                RedisSerializer.class.getPackage().getImplementationVersion(),
                NullValue.class.getPackage().getImplementationVersion());
        emit("v1-default-dto.json", new GenericJackson2JsonRedisSerializer().serialize(sample()));
        emit("v2-default-dto.json", new GenericJackson2JsonRedisSerializerV2().serialize(sample()));
        emit("v1-custom-dto.json", new GenericJackson2JsonRedisSerializer("java_class").serialize(sample()));
        emit("v2-custom-dto.json", new GenericJackson2JsonRedisSerializerV2("java_class").serialize(sample()));
        emit("v1-nested.json", new GenericJackson2JsonRedisSerializer().serialize(nested()));
        emit("v2-nested.json", new GenericJackson2JsonRedisSerializerV2().serialize(nested()));
        emit("v1-default-null-value.json", new GenericJackson2JsonRedisSerializer().serialize(NullValue.INSTANCE));
        emit("v2-default-null-value.json", new GenericJackson2JsonRedisSerializerV2().serialize(NullValue.INSTANCE));
        emit("v1-custom-null-value.json", new GenericJackson2JsonRedisSerializer("java_class").serialize(NullValue.INSTANCE));
        emit("v2-custom-null-value.json", new GenericJackson2JsonRedisSerializerV2("java_class").serialize(NullValue.INSTANCE));
        emit("v1-string.json", new GenericJackson2JsonRedisSerializer().serialize("synthetic-value"));
        emit("v2-string.json", new GenericJackson2JsonRedisSerializerV2().serialize("synthetic-value"));
    }

    @Test
    public void bothVariantsPreserveScalarNumberBytesAndReadTypes() {
        GenericJackson2JsonRedisSerializer v1 = new GenericJackson2JsonRedisSerializer();
        GenericJackson2JsonRedisSerializerV2 v2 = new GenericJackson2JsonRedisSerializerV2();
        for (RedisSerializer<Object> serializer : Arrays.<RedisSerializer<Object>>asList(v1, v2)) {
            String variant = serializer == v1 ? "v1" : "v2";
            assertScalarNumber(serializer, 7, "7", Integer.class, 7, scalarFixture(variant + "-integer.json"));
            // Stored version/compensation callers use Number.longValue(), not a Long cast.
            assertScalarNumber(serializer, 7L, "7", Integer.class, 7, scalarFixture(variant + "-small-long.json"));
            assertScalarNumber(serializer, 2147483648L, "2147483648", Long.class, 2147483648L,
                    scalarFixture(variant + "-large-long.json"));
            assertScalarNumber(serializer, 1.25d, "1.25", Double.class, 1.25d, scalarFixture(variant + "-double.json"));
        }
        assertEquals(Long.valueOf(7), v1.deserialize(scalarFixture("v1-small-long.json"), Long.class));
        assertEquals(Long.valueOf(7), v2.deserialize(scalarFixture("v2-small-long.json"), Long.class));
    }

    @Test
    public void bothVariantsPreservePrimitiveNullCoercion() {
        GenericJackson2JsonRedisSerializer v1 = new GenericJackson2JsonRedisSerializer();
        GenericJackson2JsonRedisSerializerV2 v2 = new GenericJackson2JsonRedisSerializerV2();
        assertArrayEquals(scalarFixture("v1-sample.json"), v1.serialize(sample()));
        assertArrayEquals(scalarFixture("v2-sample.json"), v2.serialize(sample()));
        byte[] candidateV1Null = json(v1.serialize(sample())).replace("\"count\":7", "\"count\":null")
                .getBytes(StandardCharsets.UTF_8);
        byte[] candidateV2Null = json(v2.serialize(sample())).replace("\"count\":7", "\"count\":null")
                .getBytes(StandardCharsets.UTF_8);
        byte[] v1Null = scalarFixture("v1-primitive-null.json");
        byte[] v2Null = scalarFixture("v2-primitive-null.json");
        assertArrayEquals(v1Null, candidateV1Null);
        assertArrayEquals(v2Null, candidateV2Null);
        assertTrue(json(v1Null).contains("\"count\":null"));
        assertTrue(json(v2Null).contains("\"count\":null"));
        // The old mapper accepts explicit null for a Java primitive and restores its zero value.
        for (SampleValue restored : Arrays.asList((SampleValue) v1.deserialize(v1Null),
                v1.deserialize(v1Null, SampleValue.class), v2.deserialize(v2Null, SampleValue.class))) {
            assertNotNull(restored);
            assertEquals("synthetic", restored.label);
            assertEquals(0, restored.count);
        }
    }

    private static void assertScalarNumber(RedisSerializer<Object> serializer, Number source,
                                           String expectedJson, Class<?> expectedType, Number expectedValue,
                                           byte[] historical) {
        byte[] bytes = serializer.serialize(source);
        assertEquals(expectedJson, json(bytes));
        assertArrayEquals(historical, bytes);
        Object restored = serializer.deserialize(bytes);
        assertNotNull(restored);
        assertEquals(expectedType, restored.getClass());
        assertEquals(expectedValue, restored);
        Object oldRestored = serializer.deserialize(historical);
        assertNotNull(oldRestored);
        assertEquals(expectedType, oldRestored.getClass());
        assertEquals(expectedValue, oldRestored);
    }

    private static void emit(String name, byte[] bytes) {
        assertArrayEquals(fixture(name), bytes, "Historical bytes changed: " + name);
        log.info("SERIALIZER_FIXTURE {} {}", name, Base64.getEncoder().encodeToString(bytes));
    }

    private static byte[] fixture(String name) {
        return fixture("boot2-baseline", name);
    }

    private static byte[] scalarFixture(String name) {
        return fixture("boot2-scalar-gson-baseline", name);
    }

    private static byte[] fixture(String directory, String name) {
        String path = "/xln/common/serializer/" + directory + "/" + name;
        try (InputStream input = GenericJacksonRedisSerializerTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "Missing immutable fixture: " + path);
            return input.readAllBytes();
        } catch (IOException exception) {
            throw new AssertionError("Cannot read immutable fixture: " + path, exception);
        }
    }

    private static void assertNullAndEmpty(RedisSerializer<Object> serializer) {
        assertArrayEquals(new byte[0], serializer.serialize(null));
        assertNull(serializer.deserialize(null));
        assertNull(serializer.deserialize(new byte[0]));
        assertNull(serializer.deserialize("null".getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertString(RedisSerializer<Object> serializer) {
        byte[] bytes = serializer.serialize("synthetic-value");
        assertEquals("\"synthetic-value\"", json(bytes));
        assertEquals("synthetic-value", serializer.deserialize(bytes));
        assertEquals("", serializer.deserialize(serializer.serialize("")));
    }

    private static void assertNullValue(RedisSerializer<Object> serializer, String typeProperty) {
        byte[] bytes = serializer.serialize(NullValue.INSTANCE);
        assertEquals("{\"" + typeProperty + "\":\"org.springframework.cache.support.NullValue\"}", json(bytes));
        assertTrue(serializer.deserialize(bytes) instanceof NullValue);
    }

    private static String json(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] withUnknownField(byte[] bytes) {
        String json = json(bytes);
        return (json.substring(0, json.length() - 1) + ",\"futureField\":\"ignored\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static SampleValue sample() {
        SampleValue value = new SampleValue();
        value.label = "synthetic";
        value.count = 7;
        return value;
    }

    private static NestedValue nested() {
        NestedValue value = new NestedValue();
        value.items = new ArrayList<>();
        value.items.add(sample());
        value.entries = new LinkedHashMap<>();
        value.entries.put("sample", sample());
        return value;
    }

    private static void assertSample(Object actual) {
        assertTrue(actual instanceof SampleValue);
        SampleValue value = (SampleValue) actual;
        assertEquals("synthetic", value.label);
        assertEquals(7, value.count);
    }

    private static void assertNested(Object actual) {
        assertTrue(actual instanceof NestedValue);
        NestedValue value = (NestedValue) actual;
        assertEquals(1, value.items.size());
        assertSample(value.items.get(0));
        assertEquals(1, value.entries.size());
        assertSample(value.entries.get("sample"));
    }

    @JsonPropertyOrder({"label", "count"})
    public static class SampleValue {
        public String label;
        public int count;
    }

    @JsonPropertyOrder({"items", "entries"})
    public static class NestedValue {
        public List<SampleValue> items;
        public Map<String, SampleValue> entries;
    }
}
