package xln.common.web.config

import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.KotlinModule
import com.google.protobuf.Message
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import xln.common.grpc.ProtobufService
import xln.common.serializer.JacksonProtoAnySerializer
import xln.common.serializer.JacksonProtoMessageSerializer

@Configuration("XLNWebConfig")
open class Config {

    @Bean
    @Primary
    open fun configureObjectMapper(protobufService: ProtobufService): ObjectMapper {

        //default handle serialize grpc message when output http
        val myModule = SimpleModule("XLN-Module")

        myModule.addSerializer(com.google.protobuf.Any::class.java, JacksonProtoAnySerializer(protobufService.getTypeRegistry()))
        myModule.addSerializer(Message::class.java, JacksonProtoMessageSerializer(protobufService.getTypeRegistry()))
        return JsonMapper.builder()
            .disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .addModule(myModule)
            .addModule(KotlinModule.Builder()
                .disable(KotlinFeature.StrictNullChecks)
                .disable(KotlinFeature.SingletonSupport).build())
            .build()
    }
}
