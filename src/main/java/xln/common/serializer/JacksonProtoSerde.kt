package xln.common.serializer

import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.*
import tools.jackson.databind.jsontype.TypeDeserializer
import tools.jackson.databind.jsontype.TypeSerializer
import com.google.protobuf.util.JsonFormat
import io.github.oshai.kotlinlogging.KotlinLogging
import xln.common.utils.ProtoUtils

private val log = KotlinLogging.logger {}

class JacksonProtoAnySerializer(private val typeRegistry: JsonFormat.TypeRegistry) : ValueSerializer<com.google.protobuf.Any>() {

    @Throws(JacksonException::class)
    override fun serialize(value: com.google.protobuf.Any, gen: JsonGenerator, serializers: SerializationContext) {
        val json = ProtoUtils.jsonUsingType(value, typeRegistry)
            ?: throw DatabindException.from(gen, "Could not write protobuf Any JSON")
        gen.writeRawValue(json)
    }

    @Throws(JacksonException::class)
    override fun serializeWithType(value: com.google.protobuf.Any, gen: JsonGenerator, serializers: SerializationContext, typeSer: TypeSerializer) {
        serialize(value, gen, serializers)
    }
}

class JacksonProtoAnyDeserializer(private val typeRegistry: JsonFormat.TypeRegistry): ValueDeserializer<com.google.protobuf.Any>() {
    @Throws(JacksonException::class)
    override fun deserialize(parser: JsonParser, deserializer: DeserializationContext): com.google.protobuf.Any {
        return try {
            val node = deserializer.readTree(parser)
            ProtoUtils.fromJson(node.toString(), com.google.protobuf.Any::class.java, typeRegistry)
        } catch (ex: Exception) {

            log.error(ex) { "" }
            throw DatabindException.from(parser, "Could not read protobuf Any JSON", ex)
        }

    }

    @Throws(JacksonException::class)
    override fun deserializeWithType(p: JsonParser, ctxt: DeserializationContext, typeDeserializer: TypeDeserializer): com.google.protobuf.Any  {

        return deserialize(p, ctxt)
    }
}
