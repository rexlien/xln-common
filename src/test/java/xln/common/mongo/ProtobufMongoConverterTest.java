package xln.common.mongo;

import com.google.protobuf.Any;
import com.google.protobuf.util.JsonFormat;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import xln.common.converter.ApiReader;
import xln.common.converter.ProtobufAnyReader;
import xln.common.converter.ProtobufWriter;
import xln.common.proto.api.Api;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
public class ProtobufMongoConverterTest {

    private final JsonFormat.TypeRegistry registry = JsonFormat.TypeRegistry.newBuilder()
            .add(Api.HttpApi.getDescriptor()).build();

    @Test
    public void httpApiRoundTripsThroughMongoConverters() {
        Api.HttpApi message = Api.HttpApi.newBuilder()
                .setUrl("/fixture").setMethod("POST").putHeader("fixture", "value").setBody("synthetic").build();
        Document document = Document.parse(new ProtobufWriter(registry).convert(message).toString());
        assertEquals(message, new ApiReader().convert(document));
    }

    @Test
    public void registeredAnyRoundTripsThroughMongoConverters() {
        Any message = Any.pack(Api.HttpApi.newBuilder().setUrl("/fixture").build());
        Document document = Document.parse(new ProtobufWriter(registry).convert(message).toString());
        assertEquals(message, new ProtobufAnyReader(registry).convert(document));
    }

    @Test
    public void malformedHttpApiPreservesNullResult() {
        assertNull(new ApiReader().convert(new Document("url", new Document("invalid", true))));
    }

    @Test
    public void unknownAnyTypePreservesNullResult() {
        Document document = new Document("@type", "type.googleapis.com/fixture.Unknown");
        assertNull(new ProtobufAnyReader(registry).convert(document));
    }

    @Test
    public void unregisteredAnyWritePreservesExplicitFailure() {
        Any message = Any.newBuilder().setTypeUrl("type.googleapis.com/fixture.Unknown").build();
        RuntimeException failure = assertThrows(RuntimeException.class, () -> new ProtobufWriter(registry).convert(message));
        assertEquals("Protobuf Message convert fail", failure.getMessage());
    }
}
