package xln.common.serializer;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.jsontype.TypeSerializer;
import com.google.gson.Gson;

public class ObjectSerializer extends ValueSerializer<Object> {


    @Override
    public void serialize(Object value, JsonGenerator gen, SerializationContext serializers) throws JacksonException {

        var gson = new Gson();

        if (value instanceof String) {
            gen.writeString(value.toString());
        } else {
            gen.writeRawValue(gson.toJson(value));
        }

    }

    @Override
    public void serializeWithType(Object value, JsonGenerator gen, SerializationContext serializers, TypeSerializer typeSer) throws JacksonException {
        this.serialize(value, gen, serializers);
    }


}
