package xln.common.expression

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import reactor.core.publisher.Mono
import reactor.netty.DisposableServer
import reactor.netty.http.server.HttpServer
import xln.common.expression.v2.ValueCondition
import xln.common.utils.CollectionUtils
import xln.common.xln.common.extension.startEvalAsync
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue

@Timeout(15)
class ExpressionCompatibilityTest {
    @Test
    fun mapPathsReturnValuesAndNullForMissingDescendants() {
        val values: Map<String, Any> = mapOf("layer2" to mapOf("layer3" to 1))

        assertEquals(1, CollectionUtils.pathGet("layer2/layer3", values))
        assertNull(CollectionUtils.pathGet("layer2/layer3/layer4", values))
        assertNull(CollectionUtils.pathGet("layer2/layer4", values))
        assertNull(CollectionUtils.pathGet("layer2/layer4/layer5", values))
    }

    @Test
    fun jsonArrayPathsNormalizeLeadingSlashesAndRejectInvalidOrOutOfRangeIndexes() {
        val mapper = ObjectMapper().registerModule(KotlinModule.Builder().build())
        val values: Map<String, Any> = mapper.readValue(JSON)

        val actions = assertInstanceOf(List::class.java, CollectionUtils.pathGet("actions", values))
        assertEquals(3, actions.size)
        assertEquals(mapOf("id" to "1", "key" to "key1", "progress" to "1"),
            CollectionUtils.pathGet("actions[0]", values))
        assertEquals("key1", CollectionUtils.pathGet("//actions[0]/key", values))
        assertNull(CollectionUtils.pathGet("actions[]", values))
        assertNull(CollectionUtils.pathGet("actions[aa]", values))
        // The legacy null assertion for index 2 contradicted its three-item fixture.
        assertEquals(mapOf("id" to "2", "key" to "key2", "progress" to 3),
            CollectionUtils.pathGet("actions[2]", values))
        assertNull(CollectionUtils.pathGet("actions[3]", values))
    }

    @Test
    fun valueConditionsPreserveNumericStringCoercion() = runBlocking {
        withTimeout(5_000) {
            val evaluator = ConditionEvaluator(Context())
            val cases = listOf(
                ValueCondition().setSrcValue(ConstantValue("7")).setOp(Const.OP_TYPE_GREATER).setTargetValue(6) to true,
                ValueCondition().setSrcValue(ConstantValue("6")).setOp(Const.OP_TYPE_GREATER_OR_EQUAL).setTargetValue(6) to true,
                ValueCondition().setSrcValue(ConstantValue("5")).setOp(Const.OP_TYPE_LESS).setTargetValue(6) to true,
                ValueCondition().setSrcValue(ConstantValue(5)).setOp(Const.OP_TYPE_LESS).setTargetValue("6") to true,
                ValueCondition().setSrcValue(ConstantValue("6")).setOp(Const.OP_TYPE_EQUAL).setTargetValue("6") to true,
                ValueCondition().setSrcValue(ConstantValue("6")).setOp(Const.OP_TYPE_GREATER).setTargetValue(6) to false
            )

            for ((condition, expected) in cases) {
                assertEquals(expected, evaluator.startEvalAsync(LogicalOperator(Const.OP_TYPE_AND, condition)))
            }
        }
    }

    @Test
    fun conditionEvaluatorResolvesLocalJsonResponsePaths() = runBlocking {
        val provider = GeneralDataProvider()
        val context = Context(provider)
        val requests = ConcurrentLinkedQueue<String>()
        val server = HttpServer.create().host("127.0.0.1").port(0).handle { request, response ->
            requests.add(request.uri())
            response.header("Content-Type", "application/json; charset=utf-8").sendString(Mono.just(JSON))
        }.bindNow(Duration.ofSeconds(3))
        val paths = listOf(
            "http://127.0.0.1:${server.port()}/expression/actions?_resPath=actions[0]/progress",
            "http://127.0.0.1:${server.port()}/expression/actions?_resPath=actions[2]/progress"
        )
        var testFailure: Throwable? = null
        try {
            withTimeout(5_000) {
                val evaluator = ConditionEvaluator(context)
                assertEquals(true, evaluator.startEvalAsync(LogicalOperator(Const.OP_TYPE_AND,
                    Condition(paths[0], Const.OP_TYPE_GREATER_OR_EQUAL, 1))))
                assertEquals(true, evaluator.startEvalAsync(LogicalOperator(Const.OP_TYPE_AND,
                    Condition(paths[1], Const.OP_TYPE_GREATER_OR_EQUAL, "3"))))
                assertEquals(false, evaluator.startEvalAsync(LogicalOperator(Const.OP_TYPE_AND,
                    Condition(paths[1], Const.OP_TYPE_GREATER_OR_EQUAL, "4"))))
            }
            assertFalse(requests.isEmpty(), "The actual provider must perform a local HTTP request")
            val allowedRequests = setOf(
                "/expression/actions?_resPath=actions[0]/progress",
                "/expression/actions?_resPath=actions[2]/progress"
            )
            for (request in requests) {
                assertTrue(allowedRequests.contains(URLDecoder.decode(request, StandardCharsets.UTF_8)), request)
            }
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            cleanUpProvider(context, provider, paths, server, testFailure)
        }
    }

    @Test
    fun progressEvaluatorResolvesLocalJsonResponsePathsAndReportsProgress() = runBlocking {
        val provider = GeneralDataProvider()
        val context = Context(provider)
        val requests = ConcurrentLinkedQueue<String>()
        val server = HttpServer.create().host("127.0.0.1").port(0).handle { request, response ->
            requests.add(request.uri())
            response.header("Content-Type", "application/json; charset=utf-8").sendString(Mono.just(JSON))
        }.bindNow(Duration.ofSeconds(3))
        val paths = listOf(
            "http://127.0.0.1:${server.port()}/expression/actions?_resPath=actions[0]/progress",
            "http://127.0.0.1:${server.port()}/expression/actions?_resPath=actions[2]/progress"
        )
        var testFailure: Throwable? = null
        try {
            withTimeout(5_000) {
                val evaluator = ProgressConditionEvaluator(context)
                val cases = listOf(
                    Triple(Condition(paths[0], Const.OP_TYPE_GREATER_OR_EQUAL, 1), 1 to 1, true),
                    Triple(Condition(paths[1], Const.OP_TYPE_GREATER_OR_EQUAL, "3"), 3 to 3, true),
                    Triple(Condition(paths[1], Const.OP_TYPE_GREATER_OR_EQUAL, "4"), 3 to 4, false)
                )
                for ((condition, expectedProgress, expectedResult) in cases) {
                    val result = evaluator.startEvalAsync(LogicalOperator(Const.OP_TYPE_AND, condition))
                    assertEquals(expectedResult, result.result)
                    assertEquals(1, result.children.size)
                    val child = result.children.single()
                    assertEquals(expectedResult, child.result)
                    assertNotNull(child.progress)
                    assertEquals(expectedProgress.first, child.progress.current)
                    assertEquals(expectedProgress.second, child.progress.target)
                }
            }
            assertFalse(requests.isEmpty(), "The actual provider must perform a local HTTP request")
            val allowedRequests = setOf(
                "/expression/actions?_resPath=actions[0]/progress",
                "/expression/actions?_resPath=actions[2]/progress"
            )
            for (request in requests) {
                assertTrue(allowedRequests.contains(URLDecoder.decode(request, StandardCharsets.UTF_8)), request)
            }
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            cleanUpProvider(context, provider, paths, server, testFailure)
        }
    }

    private fun cleanUpProvider(
        context: Context,
        provider: GeneralDataProvider,
        paths: List<String>,
        server: DisposableServer,
        testFailure: Throwable?
    ) {
        var retainedFailure = testFailure
        fun attempt(action: () -> Unit) {
            try {
                action()
            } catch (cleanupFailure: Throwable) {
                val firstFailure = retainedFailure
                if (firstFailure == null) {
                    retainedFailure = cleanupFailure
                } else if (firstFailure !== cleanupFailure) {
                    firstFailure.addSuppressed(cleanupFailure)
                }
            }
        }

        for (path in paths) {
            attempt {
                context.getSource(path, emptyMap(), "")?.cancel(true)
            }
        }
        attempt { provider.cleanCache() }
        attempt { server.disposeNow(Duration.ofSeconds(3)) }
        if (testFailure == null) {
            retainedFailure?.let { throw it }
        }
    }

    private companion object {
        val JSON = """
            {
              "actions": [
                {"id": "1", "key": "key1", "progress": "1"},
                {"id": "2", "key": "key2", "progress": "2"},
                {"id": "2", "key": "key2", "progress": 3}
              ]
            }
        """.trimIndent()
    }
}
