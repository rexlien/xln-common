package xln.common.serializer;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.exc.InvalidTypeIdException;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Characterizes the existing Gson bridge without a domain model, application context or endpoint. */
public class ObjectSerializerBridgeTest {
    private final ObjectMapper mapper = JsonMapper.builder()
            .disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8).build();

    @Test
    public void annotatedValuesPreserveNestedMapListScalarsAndUnicode() throws IOException {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("integer", 7);
        value.put("large", 2147483648L);
        value.put("fraction", 1.25d);
        value.put("enabled", true);
        value.put("text", "中文🙂");
        value.put("blank", "");
        value.put("nested", Map.of("count", 3));
        value.put("items", Arrays.asList(2L, "字", null, Map.of("count", 4)));
        value.put("emptyMap", new LinkedHashMap<>());
        value.put("emptyList", new ArrayList<>());
        value.put("nullMember", null);

        String bytes = mapper.writeValueAsString(new BridgeValue(value));
        assertEquals("{\"value\":{\"integer\":7,\"large\":2147483648,\"fraction\":1.25,\"enabled\":true,"
                + "\"text\":\"中文🙂\",\"blank\":\"\",\"nested\":{\"count\":3},"
                + "\"items\":[2,\"字\",null,{\"count\":4}],\"emptyMap\":{},\"emptyList\":[]}}", bytes);

        assertArrayEquals(fixture("bridge-nested.json"), mapper.writeValueAsBytes(new BridgeValue(value)));
        Map<?, ?> restored = assertInstanceOf(Map.class,
                mapper.readValue(fixture("bridge-nested.json"), BridgeValue.class).value);
        assertEquals(Double.class, restored.get("integer").getClass());
        assertEquals(7.0d, restored.get("integer"));
        assertEquals(Double.class, restored.get("large").getClass());
        assertEquals(2147483648.0d, restored.get("large"));
        assertEquals(Double.class, restored.get("fraction").getClass());
        assertEquals(1.25d, restored.get("fraction"));
        assertEquals(true, restored.get("enabled"));
        assertEquals("中文🙂", restored.get("text"));
        assertEquals("", restored.get("blank"));
        assertEquals(Map.of("count", 3.0d), restored.get("nested"));
        List<?> items = assertInstanceOf(List.class, restored.get("items"));
        assertEquals(Arrays.asList(2.0d, "字", null, Map.of("count", 4.0d)), items);
        assertEquals(Double.class, items.get(0).getClass());
        // Gson's default writer omits null map members but retains null list elements.
        assertFalse(restored.containsKey("nullMember"));
        assertNull(items.get(2));
        assertEquals(Map.of(), restored.get("emptyMap"));
        assertEquals(List.of(), restored.get("emptyList"));
    }

    @Test
    public void annotatedValuesPreserveEmptyMapAndNull() throws IOException {
        assertEquals("{\"value\":{}}", mapper.writeValueAsString(new BridgeValue(new LinkedHashMap<>())));
        assertArrayEquals(fixture("bridge-empty-map.json"), mapper.writeValueAsBytes(new BridgeValue(new LinkedHashMap<>())));
        Map<?, ?> empty = assertInstanceOf(Map.class,
                mapper.readValue(fixture("bridge-empty-map.json"), BridgeValue.class).value);
        assertTrue(empty.isEmpty());
        assertEquals("{\"value\":null}", mapper.writeValueAsString(new BridgeValue(null)));
        assertArrayEquals(fixture("bridge-null.json"), mapper.writeValueAsBytes(new BridgeValue(null)));
        // Jackson handles an annotated null property without invoking the custom reader.
        assertNull(mapper.readValue(fixture("bridge-null.json"), BridgeValue.class).value);
        // Direct invocation has a different existing contract: JSON null falls through to "".
        assertEquals("", readDirect(fixtureText("direct-null.json")));
    }

    @Test
    public void annotatedStringsRetainJsonQuotingAndScalarFallback() throws IOException {
        String text = "中文🙂 \"quoted\"\\\n";
        String quoted = "{\"value\":\"中文🙂 \\\"quoted\\\"\\\\\\n\"}";
        assertEquals(quoted, mapper.writeValueAsString(new BridgeValue(text)));
        assertEquals(text, mapper.readValue(quoted, BridgeValue.class).value);
        // The original byte API escapes surrogate pairs; its String API above retains the emoji.
        assertArrayEquals(fixture("bridge-string.json"), mapper.writeValueAsBytes(new BridgeValue(text)));
        assertEquals(text, mapper.readValue(fixture("bridge-string.json"), BridgeValue.class).value);
        assertEquals("{\"value\":\"\"}", mapper.writeValueAsString(new BridgeValue("")));
        assertArrayEquals(fixture("bridge-empty-string.json"), mapper.writeValueAsBytes(new BridgeValue("")));
        assertEquals("", mapper.readValue(fixture("bridge-empty-string.json"), BridgeValue.class).value);
        assertArrayEquals(fixture("bridge-string-null.json"), mapper.writeValueAsBytes(new BridgeValue("null")));
        assertEquals("null", mapper.readValue(fixture("bridge-string-null.json"), BridgeValue.class).value);

        // A top-level scalar is not a map: the existing Gson retry coerces it to String.
        for (Object scalar : Arrays.asList(7, 1.25d, true)) {
            String json = mapper.writeValueAsString(new BridgeValue(scalar));
            assertEquals("{\"value\":" + scalar + "}", json);
            String name = scalar instanceof Integer ? "bridge-integer.json"
                    : scalar instanceof Double ? "bridge-double.json" : "bridge-boolean.json";
            assertArrayEquals(fixture(name), mapper.writeValueAsBytes(new BridgeValue(scalar)));
            assertEquals(scalar.toString(), mapper.readValue(fixture(name), BridgeValue.class).value);
        }
    }

    @Test
    public void annotatedTopLevelArraysRetainEmptyStringFallback() throws IOException {
        assertEquals("{\"value\":[7,null]}",
                mapper.writeValueAsString(new BridgeValue(Arrays.asList(7, null))));
        assertArrayEquals(fixture("bridge-array.json"), mapper.writeValueAsBytes(new BridgeValue(Arrays.asList(7, null))));
        // Neither attempt accepts this ordinary value array; the outer catch returns "".
        assertEquals("", mapper.readValue(fixture("bridge-array.json"), BridgeValue.class).value);
        // Gson also accepts its array-of-map-entries encoding, including the empty array.
        assertArrayEquals(fixture("bridge-empty-array.json"), mapper.writeValueAsBytes(new BridgeValue(List.of())));
        assertEquals(Map.of(), mapper.readValue(fixture("bridge-empty-array.json"), BridgeValue.class).value);
        assertArrayEquals(fixture("bridge-entry-array.json"),
                mapper.writeValueAsBytes(new BridgeValue(List.of(List.of("key", 7)))));
        assertEquals(Map.of("key", 7.0d),
                mapper.readValue(fixture("bridge-entry-array.json"), BridgeValue.class).value);
    }

    @Test
    public void malformedInputRetainsEmptyStringFallback() throws IOException {
        // This directly exercises the legacy catch boundary, not successful application recovery.
        assertEquals("", readDirect(fixtureText("direct-malformed-object.json")));
        assertEquals("", readDirect(fixtureText("direct-malformed-array.json")));
        // Malformed enclosing JSON still fails before an annotated value can be restored.
        assertThrows(JacksonException.class,
                () -> mapper.readValue(fixture("bridge-malformed-enclosing.json"), BridgeValue.class));
    }

    @Test
    public void typedStorageBridgeOmitsNestedTypeMetadata() throws IOException {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("count", 7L);
        value.put("items", Arrays.asList(2, null));
        BridgeValue source = new BridgeValue(value);
        String expectedValue = "{\"count\":7,\"items\":[2,null]}";

        ObjectMapper compliant = Utils.createObjectMapper();
        byte[] compliantBytes = compliant.writeValueAsBytes(source);
        assertArrayEquals(fixture("utils-bridge.json"), compliantBytes);
        assertEquals(expectedValue, mapper.readTree(compliantBytes).path("value").toString());
        assertStoredBridge(compliant.readValue(compliantBytes, BridgeValue.class));
        assertStoredBridge(compliant.readValue(fixture("utils-bridge.json"), BridgeValue.class));

        int variant = 0;
        List<String> names = List.of("v1-default-bridge.json", "v2-default-bridge.json",
                "v1-custom-bridge.json", "v2-custom-bridge.json");
        for (RedisSerializer<Object> serializer : Arrays.<RedisSerializer<Object>>asList(
                new GenericJackson2JsonRedisSerializer(), new GenericJackson2JsonRedisSerializerV2(),
                new GenericJackson2JsonRedisSerializer("java_class"),
                new GenericJackson2JsonRedisSerializerV2("java_class"))) {
            byte[] bytes = serializer.serialize(source);
            byte[] historical = fixture(names.get(variant++));
            assertArrayEquals(historical, bytes);
            // The exact subtree also excludes @class/java_class and collection wrapper metadata.
            assertEquals(expectedValue, mapper.readTree(bytes).path("value").toString());
            BridgeValue restored = serializer instanceof GenericJackson2JsonRedisSerializer
                    ? ((GenericJackson2JsonRedisSerializer) serializer).deserialize(bytes, BridgeValue.class)
                    : ((GenericJackson2JsonRedisSerializerV2) serializer).deserialize(bytes, BridgeValue.class);
            assertStoredBridge(restored);
            BridgeValue oldRestored = serializer instanceof GenericJackson2JsonRedisSerializer
                    ? ((GenericJackson2JsonRedisSerializer) serializer).deserialize(historical, BridgeValue.class)
                    : ((GenericJackson2JsonRedisSerializerV2) serializer).deserialize(historical, BridgeValue.class);
            assertStoredBridge(oldRestored);
            if (variant == 2) {
                SerializationException rejected = assertThrows(SerializationException.class,
                        () -> serializer.deserialize(historical));
                assertInstanceOf(InvalidTypeIdException.class, rejected.getCause());
            } else {
                assertStoredBridge(assertInstanceOf(BridgeValue.class, serializer.deserialize(historical)));
            }
        }
    }

    private Object readDirect(String input) throws IOException {
        try (JsonParser parser = mapper.createParser(input.getBytes(StandardCharsets.UTF_8))) {
            parser.nextToken();
            return new ObjectDeserializer().deserialize(parser, null);
        }
    }

    private static String fixtureText(String name) {
        return new String(fixture(name), StandardCharsets.UTF_8);
    }

    private static byte[] fixture(String name) {
        String path = "/xln/common/serializer/boot2-scalar-gson-baseline/" + name;
        try (InputStream input = ObjectSerializerBridgeTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "Missing immutable fixture: " + path);
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError("Cannot read immutable fixture: " + path, failure);
        }
    }

    private static void assertStoredBridge(BridgeValue restored) {
        assertNotNull(restored);
        Map<?, ?> value = assertInstanceOf(Map.class, restored.value);
        assertEquals(Double.class, value.get("count").getClass());
        assertEquals(7.0d, value.get("count"));
        List<?> items = assertInstanceOf(List.class, value.get("items"));
        assertEquals(Arrays.asList(2.0d, null), items);
        assertEquals(Double.class, items.get(0).getClass());
    }

    @JsonPropertyOrder({"value"})
    public static class BridgeValue {
        @JsonSerialize(using = ObjectSerializer.class)
        @JsonDeserialize(using = ObjectDeserializer.class)
        public Object value;

        public BridgeValue() { }

        public BridgeValue(Object value) {
            this.value = value;
        }
    }
}
