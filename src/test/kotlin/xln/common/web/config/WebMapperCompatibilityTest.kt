package xln.common.web.config

import com.google.protobuf.Any as ProtoAny
import com.google.protobuf.Message
import com.fasterxml.jackson.annotation.JsonView
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.http.codec.CodecCustomizer
import org.springframework.boot.http.codec.autoconfigure.CodecsAutoConfiguration
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.*
import org.springframework.core.type.AnnotationMetadata
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.http.codec.json.JacksonJsonDecoder
import org.springframework.http.codec.json.JacksonJsonEncoder
import tools.jackson.databind.DatabindException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import xln.common.grpc.DefaultProtobufConfig
import xln.common.grpc.ProtobufService
import xln.common.proto.api.Api
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/** Public JVM linkage and the original web mapper's Spring/Boot registration and wire contract. */
class WebMapperCompatibilityTest {
    data class Envelope(val zebra: String, val alpha: Int = 7, val nullable: String? = "default")
    data class MapperHolder(val mapper: ObjectMapper)
    interface PublicView
    interface InternalView : PublicView
    data class ViewEnvelope(val gameList: List<String>, @get:JsonView(InternalView::class) val listSource: String)

    @Configuration(proxyBeanMethods = false)
    @Import(Config::class)
    open class Imported {
        @Bean open fun protobufService() = protobuf()
        @Bean open fun holder(config: Config, protobuf: ProtobufService) = MapperHolder(config.configureObjectMapper(protobuf))
    }

    @Configuration("broadOverride")
    open class BroadOverride : Config() {
        @Bean @Primary override fun configureObjectMapper(protobufService: ProtobufService): ObjectMapper = replacement
    }
    @Configuration("concreteOverride")
    open class ConcreteOverride : Config() {
        @Bean @Primary override fun configureObjectMapper(protobufService: ProtobufService): JsonMapper = JsonMapper.builder().build()
    }

    @Test
    fun oldJvmDescriptorAndStandaloneFactoryBehaviorRemainAvailable() {
        assertNotNull(Config::class.java.getConstructor())
        val method = Config::class.java.getMethod("configureObjectMapper", ProtobufService::class.java)
        assertFalse(Modifier.isFinal(method.modifiers)); assertTrue(method.isAnnotationPresent(Bean::class.java)); assertTrue(method.isAnnotationPresent(Primary::class.java))
        val oldLink = MethodHandles.publicLookup().findVirtual(Config::class.java, "configureObjectMapper",
            MethodType.methodType(ObjectMapper::class.java, ProtobufService::class.java))
        val config = Config(); val service = protobuf()
        val first = oldLink.invokeWithArguments(config, service)
        val second = oldLink.invokeWithArguments(config, service)
        assertInstanceOf(JsonMapper::class.java, first); assertInstanceOf(JsonMapper::class.java, second); assertNotSame(first, second)
    }

    @Test
    fun bootBacksOffBeforeInstantiationAndCodecsUseTheSingleManagedMapper() {
        val checked = AtomicBoolean()
        boot(Imported::class.java).withInitializer { context ->
            context.addBeanFactoryPostProcessor { factory ->
                assertFalse(factory.containsSingleton("configureObjectMapper"))
                assertArrayEquals(arrayOf("configureObjectMapper"), factory.getBeanNamesForType(JsonMapper::class.java, true, false))
                assertFalse(factory.containsBeanDefinition("jacksonJsonMapper"))
                checked.set(true)
            }
        }.run { context ->
            assertNull(context.startupFailure); assertTrue(checked.get())
            val mapper = context.getBean(JsonMapper::class.java)
            assertEquals(setOf("configureObjectMapper"), context.getBeansOfType(JsonMapper::class.java).keys)
            assertTrue(context.beanFactory.getBeanDefinition("configureObjectMapper").isPrimary)
            val config = context.getBean(Config::class.java); val protobuf = context.getBean(ProtobufService::class.java)
            assertSame(mapper, config.configureObjectMapper(protobuf)); assertSame(mapper, config.configureObjectMapper(protobuf))
            assertSame(mapper, context.getBean("configureObjectMapper")); assertSame(mapper, context.getBean(MapperHolder::class.java).mapper)
            val codecs = ServerCodecConfigurer.create()
            context.getBeansOfType(CodecCustomizer::class.java).values.forEach { it.customize(codecs) }
            assertSame(mapper, codecs.readers.map { it }.filterIsInstance<org.springframework.http.codec.DecoderHttpMessageReader<*>>()
                .map { it.decoder }.filterIsInstance<JacksonJsonDecoder>().single().mapper)
            assertSame(mapper, codecs.writers.filterIsInstance<org.springframework.http.codec.EncoderHttpMessageWriter<*>>()
                .map { it.encoder }.filterIsInstance<JacksonJsonEncoder>().single().mapper)
        }
    }

    @Test
    fun ownedMetadataRefreshesCachedTypesWithoutEagerConstructionOrReplacingDefinitions() {
        val factory = DefaultListableBeanFactory().apply { isAllowBeanDefinitionOverriding = false }
        factory.registerBeanDefinition("XLNWebConfig", RootBeanDefinition(Config::class.java))
        val definition = RootBeanDefinition().apply { factoryBeanName = "XLNWebConfig"; factoryMethodName = "configureObjectMapper"; isPrimary = true }
        factory.registerBeanDefinition("configureObjectMapper", definition)
        factory.registerAlias("configureObjectMapper", "existing-alias")
        assertArrayEquals(emptyArray<String>(), factory.getBeanNamesForType(JsonMapper::class.java, true, false))
        assertArrayEquals(arrayOf("configureObjectMapper"), factory.getBeanNamesForType(ObjectMapper::class.java, true, false))
        registrar().registerBeanDefinitions(AnnotationMetadata.introspect(Config::class.java), factory)
        assertSame(definition, factory.getBeanDefinition("configureObjectMapper"))
        assertArrayEquals(arrayOf("configureObjectMapper"), factory.getBeanNamesForType(JsonMapper::class.java, true, false))
        assertArrayEquals(arrayOf("existing-alias"), factory.getAliases("configureObjectMapper"))
        assertTrue(definition.isPrimary); assertEquals(0, factory.singletonCount)
    }

    @Test
    fun foreignDefinitionsAndBroadOverridesRemainUnmodifiedWhileConcreteOverrideUsesBootInference() {
        val factory = DefaultListableBeanFactory()
        val foreign = RootBeanDefinition(ObjectMapper::class.java)
        factory.registerBeanDefinition("configureObjectMapper", foreign)
        registrar().registerBeanDefinitions(AnnotationMetadata.introspect(Config::class.java), factory)
        assertSame(foreign, factory.getBeanDefinition("configureObjectMapper")); assertEquals(ObjectMapper::class.java, foreign.resolvableType.resolve())
        AnnotationConfigApplicationContext().use { context ->
            context.registerBean(ProtobufService::class.java, java.util.function.Supplier { protobuf() })
            context.register(BroadOverride::class.java); context.refresh()
            assertSame(replacement, context.getBean("configureObjectMapper"))
            assertSame(replacement, context.getBean(BroadOverride::class.java).configureObjectMapper(context.getBean(ProtobufService::class.java)))
            assertTrue(context.getBeansOfType(JsonMapper::class.java).isEmpty())
        }
        boot(ConcreteOverride::class.java).withBean(ProtobufService::class.java, java.util.function.Supplier { protobuf() }).run { context ->
            assertNull(context.startupFailure); assertEquals(setOf("configureObjectMapper"), context.getBeansOfType(JsonMapper::class.java).keys)
            assertFalse(context.containsBeanDefinition("jacksonJsonMapper"))
        }
    }

    @Test
    fun webMapperPreservesProtobufAnyKotlinDefaultsOrderingAndUnicodeWireBehavior() {
        val mapper = Config().configureObjectMapper(protobuf())
        val message = Api.HttpApi.newBuilder().setUrl("/historical").setMethod("POST").putHeader("fixture", "registered").setBody("synthetic-payload").build()
        // The web mapper emits plain protobuf JSON; the separate storage mapper adds java_class metadata.
        assertArrayEquals(fixture("protobuf-message-document.json"), mapper.writerFor(Message::class.java).writeValueAsBytes(message))
        assertArrayEquals(fixture("protobuf-any.json"), mapper.writeValueAsBytes(ProtoAny.pack(message)))
        assertThrows(DatabindException::class.java) { mapper.writeValueAsBytes(ProtoAny.newBuilder().setTypeUrl("type.googleapis.com/fixture.Unknown").build()) }
        assertEquals(Envelope("文字😀"), mapper.readValue("{\"zebra\":\"文字😀\"}", Envelope::class.java))
        assertEquals(Envelope("value", 0, null), mapper.readValue("{\"zebra\":\"value\",\"alpha\":null,\"nullable\":null}", Envelope::class.java))
        assertThrows(DatabindException::class.java) { mapper.readValue("{\"zebra\":\"value\",\"unknown\":true}", Envelope::class.java) }
        val text = mapper.writeValueAsString(Envelope("文字😀"))
        assertEquals("{\"zebra\":\"文字😀\",\"alpha\":7,\"nullable\":\"default\"}", text)
        val bytes = mapper.writeValueAsBytes(Envelope("文字😀"))
        assertTrue(String(bytes, StandardCharsets.UTF_8).contains("\\uD83D\\uDE00", ignoreCase = true))
        assertEquals(mapper.readTree(text), mapper.readTree(bytes))
    }

    @Test
    fun webMapperPreservesPublicUnannotatedFieldsWhileHidingInternalViewData() {
        boot(Imported::class.java).run { context ->
            assertNull(context.startupFailure)
            val mapper = context.getBean(JsonMapper::class.java)
            val value = ViewEnvelope(listOf("fixture-game"), "internal-source")
            val publicJson = mapper.readTree(mapper.writerWithView(PublicView::class.java).writeValueAsBytes(value))
            assertEquals("fixture-game", publicJson.path("gameList").path(0).asString())
            assertFalse(publicJson.has("listSource"), "Public view retains explicit internal-field filtering")
            val internalJson = mapper.readTree(mapper.writerWithView(InternalView::class.java).writeValueAsBytes(value))
            assertEquals("fixture-game", internalJson.path("gameList").path(0).asString())
            assertEquals("internal-source", internalJson.path("listSource").asString())
        }
    }

    private fun registrar(): ImportBeanDefinitionRegistrar {
        val type = Config::class.java.getAnnotation(Import::class.java).value.single().java
        return type.getDeclaredConstructor().apply { assertTrue(trySetAccessible()) }.newInstance() as ImportBeanDefinitionRegistrar
    }
    private fun boot(type: Class<*>) = ApplicationContextRunner().withAllowBeanDefinitionOverriding(false)
        .withUserConfiguration(type).withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration::class.java, CodecsAutoConfiguration::class.java))
    private fun fixture(name: String) = requireNotNull(javaClass.getResourceAsStream("/xln/common/serializer/boot2-extended-baseline/$name")).use { it.readBytes() }
    companion object {
        private val replacement = Mockito.mock(ObjectMapper::class.java)
        private fun protobuf() = ProtobufService(listOf(DefaultProtobufConfig()))
    }
}
