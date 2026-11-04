package xln.common.serializer;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.jsontype.TypeDeserializer;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import lombok.extern.slf4j.Slf4j;
import xln.common.utils.ProtoUtils;

@Slf4j
public class JacksonProtoMessageDeserializer extends ValueDeserializer<Message> {
    private JsonFormat.TypeRegistry typeRegistry = null;

    public JacksonProtoMessageDeserializer() {

    }

    public JacksonProtoMessageDeserializer(JsonFormat.TypeRegistry typeRegistry) {
        this.typeRegistry = typeRegistry;
    }

    @Override
    public Message deserialize(JsonParser parser, DeserializationContext deserializer) throws JacksonException {

        try {

            JsonNode node = deserializer.readTree(parser);
            var className = node.get("java_class").asText();
            if(typeRegistry != null) {
                return ProtoUtils.fromJson(node.toString(), className, typeRegistry);
            }
            return ProtoUtils.fromJson(node.toString(), className);
        }catch (Exception ex) {
            log.error("", ex);
            throw DatabindException.from(parser, "Could not read protobuf JSON", ex);
        }
    }

    @Override
    public Message deserializeWithType(JsonParser p, DeserializationContext ctxt, TypeDeserializer typeDeserializer) throws JacksonException {

        var typeProperty = typeDeserializer.getPropertyName();
        try {
            JsonNode node = ctxt.readTree(p);
            var className = node.get(typeProperty).asText();
            return ProtoUtils.fromJson(node.toString(), className, typeRegistry);
        }catch (Exception ex) {
            log.error("", ex);
        }
        return null;
    }


}
