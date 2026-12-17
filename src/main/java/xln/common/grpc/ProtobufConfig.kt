package xln.common.grpc


import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.ValueDeserializerModifier
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.impl.UnsupportedTypeDeserializer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import com.google.protobuf.Descriptors
import com.google.protobuf.Message
import com.google.protobuf.util.JsonFormat.TypeRegistry
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import xln.common.proto.api.Api
import xln.common.serializer.*
import xln.common.utils.ProtoUtils

interface ProtobufConfigAware {

    //should return all the protobuf type that used as Any
    fun getTypeDescriptor() : List<Descriptors.Descriptor>

}

@Component
class DefaultProtobufConfig : ProtobufConfigAware{
    override fun getTypeDescriptor(): List<Descriptors.Descriptor> {
        return mutableListOf(Api.HttpApi.getDescriptor())
    }
}


@Service
class ProtobufService(private val protobufConfigAwares: List<ProtobufConfigAware>) {

    private val protobufRegistry : TypeRegistry =
            run {
                val typeRegistryBuilder = TypeRegistry.newBuilder()
                protobufConfigAwares.forEach {
                    typeRegistryBuilder.add(it.getTypeDescriptor())
                }
                typeRegistryBuilder.build()
            }


    fun getTypeRegistry() : TypeRegistry {
        return protobufRegistry
    }

    fun createObjectMapper(): ObjectMapper = objectMapperBuilder().build()

    fun createRestRequestMapper(): ObjectMapper = objectMapperBuilder()
        .constructorDetector(Utils.REST_REQUEST_CONSTRUCTOR_DETECTOR)
        .build()

    private fun objectMapperBuilder(): JsonMapper.Builder {

        val objMapper = Utils.createObjectMapper()
        val module = SimpleModule()
        module.addSerializer(com.google.protobuf.Any::class.java, JacksonProtoAnySerializer(protobufRegistry))
        module.addDeserializer(com.google.protobuf.Any::class.java, JacksonProtoAnyDeserializer(protobufRegistry))
        module.addSerializer(com.google.protobuf.Message::class.java, JacksonProtoMessageSerializer(protobufRegistry))
        module.addDeserializer(com.google.protobuf.Message::class.java, JacksonProtoMessageDeserializer(protobufRegistry))
        module.setDeserializerModifier(object : ValueDeserializerModifier() {
            override fun modifyDeserializer(config: DeserializationConfig, beanDescRef: BeanDescription.Supplier,
                                            deserializer: ValueDeserializer<*>): ValueDeserializer<*> {
                val type = beanDescRef.type
                // Protobuf fields are not writable POJO properties: the fallback can silently return an empty message.
                if (type.isConcrete && type.isTypeOrSubTypeOf(Message::class.java)
                    && !type.isTypeOrSubTypeOf(com.google.protobuf.Any::class.java)
                    && deserializer is BeanDeserializerBase) {
                    return UnsupportedTypeDeserializer(type,
                        "Unsupported concrete protobuf message ${type.rawClass.name}; read as com.google.protobuf.Message")
                }
                return deserializer
            }
        })
        return objMapper.rebuild<JsonMapper, JsonMapper.Builder>().addModule(module)
    }

    fun toJson(message: Message) : String {
        return ProtoUtils.jsonUsingType(message, protobufRegistry)
    }

     fun <T : Message> fromJson(json: String, clazz: Class<T>) : T {
        return ProtoUtils.fromJson(json, clazz, protobufRegistry)
    }
}
