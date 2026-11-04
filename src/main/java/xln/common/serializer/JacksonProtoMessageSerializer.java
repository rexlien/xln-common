package xln.common.serializer;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.jsontype.TypeSerializer;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import xln.common.utils.ProtoUtils;

import static tools.jackson.core.JsonToken.START_OBJECT;

public class JacksonProtoMessageSerializer extends ValueSerializer<Message> {

    private JsonFormat.TypeRegistry typeRegistry = null;
    public JacksonProtoMessageSerializer() {

    }

    public JacksonProtoMessageSerializer(JsonFormat.TypeRegistry typeRegistry) {

        this.typeRegistry = typeRegistry;
    }


    @Override
    public void serialize(Message value, JsonGenerator gen, SerializationContext serializers) throws JacksonException {

        String protoStr = typeRegistry != null
                ? ProtoUtils.jsonUsingType(value, typeRegistry) : ProtoUtils.json(value);
        if (protoStr == null) {
            throw DatabindException.from(gen, "Could not write protobuf JSON");
        }
        gen.writeRawValue(protoStr);
    }

    @Override
    public void serializeWithType(Message value, JsonGenerator gen, SerializationContext serializers, TypeSerializer typeSer) throws JacksonException {

        var protoStr = "";
        if(typeRegistry != null) {
            protoStr = ProtoUtils.jsonUsingType(value, typeRegistry);
        } else {
            protoStr = ProtoUtils.json(value);
        }
        if (protoStr == null) {
            throw DatabindException.from(gen, "Could not write protobuf JSON");
        }

        var typeId = typeSer.typeId(value, START_OBJECT);
        typeSer.writeTypePrefix(gen, serializers, typeId);

        //to merge with type field properly, strip curly bracket
        protoStr = protoStr.substring(1, protoStr.length() - 1);
        gen.writeRaw(",");
        gen.writeRaw(protoStr);
        typeSer.writeTypeSuffix(gen, serializers, typeId);

    }




}
