package xln.common.serializer;

import tools.jackson.databind.DatabindException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.exc.InvalidDefinitionException;
import tools.jackson.databind.json.JsonMapper;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import xln.common.grpc.DefaultProtobufConfig;
import xln.common.grpc.ProtobufService;
import xln.common.proto.api.Api;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Characterizes owning protobuf paths against independently verified original bytes. */
@Timeout(5)
public class HistoricalProtobufSerializerTest {
    private final ProtobufService protobuf = new ProtobufService(List.of(new DefaultProtobufConfig()));

    @Test
    public void owningMapperReadsHistoricalMessageAndRegisteredAny() throws IOException {
        ObjectMapper mapper = protobuf.createObjectMapper();
        Api.HttpApi expected = api();
        assertEquals(expected, mapper.readValue(fixture("protobuf-message.json"), Message.class));
        assertEquals(Any.pack(expected), mapper.readValue(fixture("protobuf-any.json"), Any.class));
        assertEquals(Any.pack(expected), new ProtoRedisSerializer().deserialize(fixture("protobuf-any.bin")));
        assertEquals(expected, protobuf.fromJson(text("protobuf-message-document.json"), Api.HttpApi.class));
        assertEquals(Any.pack(expected), protobuf.fromJson(text("protobuf-any-document.json"), Any.class));

        JsonNode old = oldCases().get("owningProtobufConcreteMessage");
        assertEquals("rejected", old.path("status").asText());
        assertEquals("com.fasterxml.jackson.databind.exc.InvalidDefinitionException", old.path("exceptionChain").get(0).asText());
        // Ordinary POJO introspection must not turn the historical rejection into an empty protobuf message.
        InvalidDefinitionException concrete = assertThrows(InvalidDefinitionException.class,
                () -> mapper.readValue(fixture("protobuf-message.json"), Api.HttpApi.class));
        assertEquals(Api.HttpApi.class, concrete.getType().getRawClass());
        assertTrue(concrete.getMessage().contains("Unsupported concrete protobuf message " + Api.HttpApi.class.getName()));
    }

    @Test
    public void owningMapperPreservesHistoricalMetadataAndUnknownFields() throws IOException {
        ObjectMapper mapper = protobuf.createObjectMapper();
        byte[] message = fixture("protobuf-message.json");
        byte[] packed = fixture("protobuf-any.json");
        JsonNode messageJson = JsonMapper.builder().build().readTree(message);
        JsonNode anyJson = JsonMapper.builder().build().readTree(packed);
        assertEquals(Api.HttpApi.class.getName(), messageJson.path("java_class").asText());
        assertEquals("type.googleapis.com/xln.common.proto.api.HttpApi", anyJson.path("@type").asText());
        assertFalse(anyJson.has("java_class"));
        assertEquals(api(), mapper.readValue(fixture("protobuf-message-unknown.json"), Message.class));
        assertArrayEquals(message, mapper.writeValueAsBytes(api()));
        assertArrayEquals(packed, mapper.writeValueAsBytes(Any.pack(api())));
        assertEquals(text("protobuf-message-document.json"), protobuf.toJson(api()));
        assertEquals(text("protobuf-any-document.json"), protobuf.toJson(Any.pack(api())));
        assertArrayEquals(fixture("protobuf-any.bin"), new ProtoRedisSerializer().serialize(Any.pack(api())));
    }

    @Test
    public void owningMapperPreservesUnregisteredAnyFailure() throws IOException {
        assertEquals("rejected", oldCases().path("unregisteredAnyWrite").path("status").asText());
        assertEquals("com.fasterxml.jackson.databind.JsonMappingException", oldCases().path("unregisteredAnyWrite")
                .path("exceptionChain").get(0).asText());
        Any unknown = Any.newBuilder().setTypeUrl("type.googleapis.com/fixture.Unknown").build();
        DatabindException failure = assertThrows(DatabindException.class,
                () -> protobuf.createObjectMapper().writeValueAsBytes(unknown));
        assertTrue(failure.getMessage().contains("Could not write protobuf Any JSON"));
    }

    private static JsonNode oldCases() throws IOException {
        return JsonMapper.builder().build().readTree(fixture("old-reader-observations.json")).path("cases");
    }

    private static Api.HttpApi api() {
        return Api.HttpApi.newBuilder().setUrl("/historical").setMethod("POST")
                .putHeader("fixture", "registered").setBody("synthetic-payload").build();
    }

    private static String text(String name) {
        return new String(fixture(name), StandardCharsets.UTF_8);
    }

    private static byte[] fixture(String name) {
        String path = "/xln/common/serializer/boot2-extended-baseline/" + name;
        try (InputStream input = HistoricalProtobufSerializerTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "Missing immutable historical fixture: " + path);
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError("Cannot read immutable historical fixture: " + path, failure);
        }
    }
}
