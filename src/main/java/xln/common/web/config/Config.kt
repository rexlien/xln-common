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
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.core.type.AnnotationMetadata
import xln.common.grpc.ProtobufService
import xln.common.serializer.JacksonProtoAnySerializer
import xln.common.serializer.JacksonProtoMessageSerializer

@Configuration("XLNWebConfig")
@Import(WebMapperTypeRegistrar::class)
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
            .enable(MapperFeature.DEFAULT_VIEW_INCLUSION)
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .addModule(myModule)
            .addModule(KotlinModule.Builder()
                .disable(KotlinFeature.StrictNullChecks)
                .disable(KotlinFeature.SingletonSupport).build())
            .build()
    }
}

/** Publish the existing factory's concrete type without changing its public JVM return descriptor. */
private class WebMapperTypeRegistrar : ImportBeanDefinitionRegistrar {
    override fun registerBeanDefinitions(importingClassMetadata: AnnotationMetadata, registry: BeanDefinitionRegistry) {
        // This adaptation requires the normal Spring registry's public metadata-cache invalidation API.
        val factory = registry as? ConfigurableListableBeanFactory ?: return
        if (!registry.containsBeanDefinition("configureObjectMapper")) return
        val definition = registry.getBeanDefinition("configureObjectMapper") as? RootBeanDefinition ?: return
        if (definition.instanceSupplier != null) return
        if (definition.factoryMethodName != "configureObjectMapper") return
        val factoryName = definition.factoryBeanName ?: return
        if (!registry.containsBeanDefinition(factoryName)) return
        // Only the exact original factory is owned here. Subclass and replacement factories retain their own inference.
        val owner = registry.getBeanDefinition(factoryName)
        if (owner.beanClassName != Config::class.java.name || owner.factoryMethodName != null) return
        if (owner is RootBeanDefinition && owner.instanceSupplier != null) return
        val method = Config::class.java.getMethod("configureObjectMapper", ProtobufService::class.java)
        if (definition.resolvedFactoryMethod?.let { it != method } == true) return
        definition.setTargetType(JsonMapper::class.java)
        factory.clearMetadataCache()
    }
}
