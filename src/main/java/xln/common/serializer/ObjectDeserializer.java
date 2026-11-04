package xln.common.serializer;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.jsontype.TypeDeserializer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;

//string to Gson converted object, strip type information
@Slf4j
public class ObjectDeserializer extends ValueDeserializer<Object> {

    public ObjectDeserializer() {

    }

    @Override
    public Object deserialize(JsonParser parser, DeserializationContext deserializer) {

        try {
            Gson gson = new GsonBuilder().create();
            JsonNode node = parser.readValueAsTree();

            String text = "";
            if(node.isObject()) {

                text = node.toString();
            }
            else {
                text = node.toString();
                if (text == null) {
                    return "";
                }
            }

            try {
                var map = gson.fromJson(text, new TypeToken<Map<Object, Object>>() {}.getType());
                if(map != null) {
                    return map;
                }

            }catch (JsonSyntaxException ex) {

                //if it's not json format return whole string
                log.info("json parse error, ignore and return as string: " + text);
                text = gson.fromJson(text, String.class);
                return text;
            }

        } catch (Exception ex) {
            log.error("", ex);
            return "";
        }
        return "";

    }

    @Override
    public Object deserializeWithType(JsonParser p, DeserializationContext ctxt, TypeDeserializer typeDeserializer) throws JacksonException {
        return this.deserialize(p, ctxt);
    }

    @Override
    public Object deserializeWithType(JsonParser p, DeserializationContext ctxt, TypeDeserializer typeDeserializer, Object intoValue) throws JacksonException {
        return this.deserialize(p, ctxt);
    }
}
