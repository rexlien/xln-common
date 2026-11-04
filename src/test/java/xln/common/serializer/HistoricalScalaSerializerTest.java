package xln.common.serializer;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.SerializationException;
import scala.Option;
import scala.Tuple2;
import scala.collection.immutable.List;
import scala.collection.immutable.Map;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/** Reads immutable Scala 2.12 producer bytes using the candidate Scala 2.13 module. */
@Slf4j
public class HistoricalScalaSerializerTest {
    @JsonPropertyOrder({"items", "entries", "present", "absent"})
    public static class ScalaEnvelope {
        public List<String> items;
        public Map<String, String> entries;
        public Option<String> present;
        public Option<String> absent;

        public static ScalaEnvelope sample() {
            ScalaEnvelope sample = new ScalaEnvelope();
            sample.items = scala.collection.immutable.List$.MODULE$.<String>empty()
                    .$colon$colon("second").$colon$colon("first");
            sample.entries = scala.collection.immutable.Map$.MODULE$.<String, String>empty()
                    .$plus(new Tuple2<>("key", "value"));
            sample.present = Option.apply("some-value");
            sample.absent = Option.empty();
            return sample;
        }
    }

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Test
    public void v2ReadsHistoricalScala212ListMapAndOptions() {
        assertEquals("2.12.15", observations().path("runtime").path("scalaLibrary").asText());
        assertTrue(scala.util.Properties.versionNumberString().startsWith("2.13."), "Candidate Scala binary line");
        assertEquals("success", oldCase("v2ScalaTypedListMapSomeNone").asText());
        assertScala(new GenericJackson2JsonRedisSerializerV2().deserialize(fixture("v2-scala-default.json"), ScalaEnvelope.class));
        assertScala(new GenericJackson2JsonRedisSerializerV2("java_class")
                .deserialize(fixture("v2-scala-custom.json"), ScalaEnvelope.class));
    }

    @Test
    public void v2PreservesHistoricalScalaGenericReadDisposition() {
        assertEquals("success", oldCase("v2ScalaCustomGeneric").asText());
        Object restored = new GenericJackson2JsonRedisSerializerV2("java_class")
                .deserialize(fixture("v2-scala-custom.json"));
        assertScala(restored);
        JsonNode oldSemantic = tree(fixture("v2-scala-custom.json"));
        ((tools.jackson.databind.node.ObjectNode) oldSemantic).remove("java_class");
        assertEquals(oldSemantic, JSON.valueToTree(semantic((ScalaEnvelope) restored)));

        JsonNode old = oldCase("v2ScalaDefaultGeneric");
        assertEquals("rejected", old.path("status").asText());
        SerializationException rejected = assertThrows(SerializationException.class,
                () -> new GenericJackson2JsonRedisSerializerV2().deserialize(fixture("v2-scala-default.json")));
        assertEquals(strings(old.path("exceptionChain")).stream()
                .map(name -> name.replace("com.fasterxml.jackson.databind.", "tools.jackson.databind.")).toList(),
                exceptionChain(rejected));
        assertTrue(exceptionChain(rejected).contains("tools.jackson.databind.exc.InvalidTypeIdException"));
    }

    @Test
    public void v2ComparesScala213OutputWithHistoricalRepresentation() {
        compare("v2-scala-default.json", new GenericJackson2JsonRedisSerializerV2().serialize(ScalaEnvelope.sample()));
        compare("v2-scala-custom.json", new GenericJackson2JsonRedisSerializerV2("java_class").serialize(ScalaEnvelope.sample()));
    }

    private static void compare(String name, byte[] actual) {
        byte[] historical = fixture(name);
        JsonNode expected = tree(historical);
        JsonNode candidate = tree(actual);
        assertEquals(expected, candidate, "Historical Scala JSON values/type metadata changed: " + name);
        if (name.contains("custom")) {
            assertEquals(ScalaEnvelope.class.getName(), candidate.path("java_class").asText());
        } else {
            assertFalse(candidate.has("@class"));
            assertFalse(candidate.has("java_class"));
        }
        log.info("HISTORICAL_SCALA_REPRESENTATION fixture={} oldScala={} candidateScala={} exactBytes={} historical={} candidate={}",
                name, observations().path("runtime").path("scalaLibrary").asText(),
                scala.util.Properties.versionNumberString(), Arrays.equals(historical, actual), expected, candidate);
    }

    private static void assertScala(Object value) {
        assertInstanceOf(ScalaEnvelope.class, value);
        ScalaEnvelope actual = (ScalaEnvelope) value;
        ScalaEnvelope expected = ScalaEnvelope.sample();
        assertEquals(expected.items, actual.items);
        assertEquals(expected.entries, actual.entries);
        assertTrue(actual.present.isDefined());
        assertEquals("some-value", actual.present.get());
        assertTrue(actual.absent.isEmpty());
        assertEquals(java.util.List.of("first", "second"), semantic(actual).get("items"));
        assertEquals(java.util.Map.of("key", "value"), semantic(actual).get("entries"));
    }

    private static java.util.Map<String, Object> semantic(ScalaEnvelope value) {
        java.util.List<String> items = new ArrayList<>();
        scala.collection.Iterator<String> itemIterator = value.items.iterator();
        while (itemIterator.hasNext()) {
            items.add(itemIterator.next());
        }
        java.util.Map<String, String> entries = new TreeMap<>();
        scala.collection.Iterator<Tuple2<String, String>> entryIterator = value.entries.iterator();
        while (entryIterator.hasNext()) {
            Tuple2<String, String> entry = entryIterator.next();
            entries.put(entry._1(), entry._2());
        }
        java.util.Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("entries", entries);
        result.put("present", value.present.isDefined() ? value.present.get() : null);
        result.put("absent", value.absent.isDefined() ? value.absent.get() : null);
        return result;
    }

    private static java.util.List<String> strings(JsonNode values) {
        java.util.List<String> result = new ArrayList<>();
        values.forEach(value -> result.add(value.asText()));
        return result;
    }

    private static java.util.List<String> exceptionChain(Throwable failure) {
        java.util.List<String> result = new ArrayList<>();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            result.add(cause.getClass().getName());
        }
        return result;
    }

    private static JsonNode oldCase(String name) {
        return observations().path("cases").path(name);
    }

    private static JsonNode observations() {
        return tree(fixture("old-reader-observations.json"));
    }

    private static JsonNode tree(byte[] bytes) {
        try {
            return JSON.readTree(bytes);
        } catch (JacksonException failure) {
            throw new AssertionError("Cannot read immutable JSON fixture", failure);
        }
    }

    private static byte[] fixture(String name) {
        String path = "/xln/common/serializer/boot2-extended-baseline/" + name;
        try (InputStream input = HistoricalScalaSerializerTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "Missing immutable fixture: " + path);
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError("Cannot read immutable fixture: " + path, failure);
        }
    }
}
