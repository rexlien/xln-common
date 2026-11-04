package xln.common.serializer

import com.fasterxml.jackson.annotation.JsonPropertyOrder
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.data.redis.serializer.SerializationException

/** Candidate reads immutable old-runtime bytes; no fixture is generated or updated here. */
class HistoricalKotlinSerializerTest {
    @JsonPropertyOrder("required", "defaulted", "nullable", "nested")
    data class KotlinEnvelope(
        val required: String,
        val defaulted: String = "default-label",
        val nullable: String? = "default-nullable",
        val nested: List<Map<String, String?>> = emptyList()
    )

    private val json = JsonMapper.builder().build()
    private val logger = KotlinLogging.logger {}

    @Test
    fun bothVariantsReadHistoricalNestedKotlinValues() {
        for (variant in listOf("v1", "v2")) {
            for (kind in listOf("full", "unknown")) {
                assertEquals("success", oldCase(variant + "Kotlin" + kind).asText())
                assertEquals(sample(), read(variant, fixture("$variant-kotlin-$kind.json")))
            }
            val generic = oldCase(variant + "KotlinGeneric")
            assertEquals("rejected", generic.path("status").asText())
            val failure = assertThrows(SerializationException::class.java) {
                readGeneric(variant, fixture("$variant-kotlin-full.json"))
            }
            assertEquals(candidateExceptionChain(generic), exceptionChain(failure))
            assertTrue(exceptionChain(failure).contains("tools.jackson.databind.exc.InvalidTypeIdException"))

            val oldImmutable = oldCase(variant + "KotlinImmutableListTyped")
            val restored: KotlinEnvelope
            try {
                restored = read(variant, fixture("$variant-kotlin-immutable-list.json"))
            } catch (rejection: SerializationException) {
                assertEquals("v1", variant, "V2's old supported immutable-list input must remain readable")
                assertEquals("rejected", oldImmutable.path("status").asText())
                assertEquals(candidateExceptionChain(oldImmutable), exceptionChain(rejection))
                logger.info { "HISTORICAL_KOTLIN_IMMUTABLE variant=$variant old=rejected candidate=rejected chain=${exceptionChain(rejection)}" }
                continue
            }
            assertEquals(sample(), restored, "Immutable-list restoration must preserve exact values")
            if (variant == "v2") {
                assertEquals("typed-restoration", oldImmutable.path("status").asText())
                assertEquals(oldImmutable.path("semanticValue"), json.valueToTree<JsonNode>(restored))
            } else {
                assertEquals("rejected", oldImmutable.path("status").asText())
            }
            logger.info { "HISTORICAL_KOTLIN_IMMUTABLE variant=$variant old=${oldImmutable.path("status").asText()} candidate=typed-restoration semantic=${json.valueToTree<JsonNode>(restored)}" }
        }
    }

    @Test
    fun bothVariantsPreserveMissingFieldDefaultsAndExplicitNullableNull() {
        for (variant in listOf("v1", "v2")) {
            assertEquals("success", oldCase(variant + "Kotlinmissing").asText())
            assertEquals(KotlinEnvelope("required-value"), read(variant, fixture("$variant-kotlin-missing.json")))
            val explicitNull = read(variant, fixture("$variant-kotlin-full.json"))
            assertNull(explicitNull.nullable, "Explicit null must not become the constructor default")
            assertEquals("explicit-label", explicitNull.defaulted)
            assertEquals("value", explicitNull.nested.single()["present"])
            assertTrue(explicitNull.nested.single().containsKey("nullable"))
            assertNull(explicitNull.nested.single()["nullable"])
        }
    }

    @Test
    fun bothVariantsPreserveNonNullableInputFailures() {
        for (variant in listOf("v1", "v2")) {
            val old = oldCase(variant + "KotlinRequiredNull")
            assertEquals("rejected", old.path("status").asText())
            val failure = assertThrows(SerializationException::class.java) {
                read(variant, fixture("$variant-kotlin-required-null.json"))
            }
            assertEquals(listOf(SerializationException::class.java.name,
                "com.fasterxml.jackson.module.kotlin.MissingKotlinParameterException"), oldExceptionChain(old))
            assertEquals(listOf(SerializationException::class.java.name,
                "tools.jackson.module.kotlin.KotlinInvalidNullException"), exceptionChain(failure))
            assertTrue(failure.message.orEmpty().contains("required"))
            logger.info { "HISTORICAL_KOTLIN_REQUIRED_NULL variant=$variant old=${oldExceptionChain(old)} candidate=${exceptionChain(failure)} outcome=rejected" }
        }
    }

    @Test
    fun bothVariantsPreserveHistoricalKotlinOutputMetadata() {
        for (variant in listOf("v1", "v2")) {
            val actual = if (variant == "v1") GenericJackson2JsonRedisSerializer().serialize(sample())
                else GenericJackson2JsonRedisSerializerV2().serialize(sample())
            assertArrayEquals(fixture("$variant-kotlin-full.json"), actual, "$variant historical output changed")
            val tree = json.readTree(actual)
            assertFalse(tree.has("@class"), "Final Kotlin model must retain its original typing contract")
            if (variant == "v1") {
                assertEquals("java.util.ArrayList", tree.path("nested").path(0).asText())
                assertEquals("java.util.LinkedHashMap", tree.path("nested").path(1).path(0).path("@class").asText())
            } else {
                assertFalse(tree.path("nested").path(0).has("@class"))
                assertEquals("value", tree.path("nested").path(0).path("present").asText())
            }
        }
    }

    private fun sample(): KotlinEnvelope {
        val nested = LinkedHashMap<String, String?>()
        nested["present"] = "value"
        nested["nullable"] = null
        val items = ArrayList<Map<String, String?>>()
        items.add(nested)
        return KotlinEnvelope("required-value", "explicit-label", null, items)
    }

    private fun read(variant: String, bytes: ByteArray): KotlinEnvelope =
        if (variant == "v1") GenericJackson2JsonRedisSerializer().deserialize(bytes, KotlinEnvelope::class.java)!!
        else GenericJackson2JsonRedisSerializerV2().deserialize(bytes, KotlinEnvelope::class.java)!!

    private fun readGeneric(variant: String, bytes: ByteArray): Any? =
        if (variant == "v1") GenericJackson2JsonRedisSerializer().deserialize(bytes)
        else GenericJackson2JsonRedisSerializerV2().deserialize(bytes)

    private fun oldCase(name: String): JsonNode =
        json.readTree(fixture("old-reader-observations.json")).path("cases").path(name)

    private fun oldExceptionChain(observation: JsonNode): List<String> =
        observation.path("exceptionChain").values().map { it.asText() }

    private fun candidateExceptionChain(observation: JsonNode): List<String> =
        oldExceptionChain(observation).map { it.replace("com.fasterxml.jackson.databind.", "tools.jackson.databind.") }

    private fun exceptionChain(failure: Throwable): List<String> =
        generateSequence(failure) { it.cause }.map { it.javaClass.name }.toList()

    private fun fixture(name: String): ByteArray {
        val path = "/xln/common/serializer/boot2-extended-baseline/$name"
        val input = requireNotNull(javaClass.getResourceAsStream(path)) { "Missing immutable fixture: $path" }
        return input.use { it.readBytes() }
    }
}
