package xln.common.cache

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Answers
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.stubbing.Answer
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.data.redis.connection.MessageListener
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import reactor.core.Disposable
import reactor.core.Disposables
import reactor.core.publisher.Flux
import xln.common.config.CacheConfig
import xln.common.service.CacheService
import xln.common.service.RedisService
import java.util.function.Consumer
import java.util.function.Supplier

@Timeout(5)
class CacheControllerCompatibilityTest {
    @Test
    fun inactiveSourceKeepsNullableConsumerContract() {
        val controller = controller()
        assertNull(controller.subscribeMessageSrc(null))
    }

    @Test
    fun activeSourceRejectsNullConsumerAndDeliversValues() {
        val controller = controller()
        setField(controller, "messageListenerContainer", mock(RedisMessageListenerContainer::class.java))
        setField(controller, "messageSrc", Flux.just<Any>("fixture"))
        assertThrows(NullPointerException::class.java) { controller.subscribeMessageSrc(null) }
        val received = mutableListOf<Any>()
        controller.subscribeMessageSrc(Consumer { received.add(it) })
        assertEquals(listOf("fixture"), received)
    }

    @Test
    fun narrowContextClosesCacheSubscription() {
        val controller = controller()
        val subscription = Disposables.single()
        setField(controller, "cacheSubscriber", subscription)
        AnnotationConfigApplicationContext().use { context ->
            context.registerBean(CacheController::class.java, Supplier { controller })
            context.refresh()
            assertFalse(subscription.isDisposed)
        }
        assertTrue(subscription.isDisposed)
    }

    @Test
    fun cancelledSourceRemovesOnlyItsOwnRedisListener() {
        val registered = mutableListOf<MessageListener>()
        val removed = mutableListOf<MessageListener>()
        val listenerContainer = mock(RedisMessageListenerContainer::class.java, Answer<Any?> { invocation ->
            when (invocation.method.name) {
                "addMessageListener" -> {
                    registered.add(invocation.getArgument(0, MessageListener::class.java))
                    null
                }
                "removeMessageListener" -> {
                    removed.add(invocation.getArgument(0, MessageListener::class.java))
                    null
                }
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        })
        val redis = mock(RedisService::class.java)
        val serverName = "owned-listener-test"
        `when`(redis.getTemplate(serverName, com.google.protobuf.Any::class.java))
            .thenReturn(RedisTemplate<String, com.google.protobuf.Any>())
        `when`(redis.getMessageListener(serverName)).thenReturn(listenerContainer)
        val config = CacheConfig().setCacheControllerConfig(CacheConfig.CacheControllerConfig()
            .setRedisServerName(serverName).setTopicPattern("owned-listener-test")
            .setSubscriber(true))
        val context = AnnotationConfigApplicationContext()
        var first: Disposable? = null
        var second: Disposable? = null
        try {
            context.registerBean(CacheController::class.java, Supplier {
                CacheController(redis, mock(CacheService::class.java), config)
            })
            context.refresh()
            val controller = context.getBean(CacheController::class.java)
            assertEquals(1, registered.size, "Constructor must register its actual owning cache listener")
            val owningListener = registered[0]
            first = controller.subscribeMessageSrc(Consumer { })
            second = controller.subscribeMessageSrc(Consumer { })
            assertNotNull(first)
            assertNotNull(second)
            assertEquals(3, registered.size)
            val firstListener = registered[1]
            val secondListener = registered[2]
            assertNotSame(owningListener, firstListener)
            assertNotSame(firstListener, secondListener)
            assertTrue(removed.isEmpty())

            first!!.dispose()
            assertTrue(first!!.isDisposed)
            assertFalse(second!!.isDisposed)
            verify(listenerContainer).removeMessageListener(firstListener)
            verify(listenerContainer, never()).removeMessageListener(secondListener)
            verify(listenerContainer, never()).removeMessageListener(owningListener)
            assertEquals(1, removed.size)
            assertSame(firstListener, removed.single())

            second!!.dispose()
            verify(listenerContainer).removeMessageListener(secondListener)
            verify(listenerContainer, never()).removeMessageListener(owningListener)
            assertEquals(2, removed.size)
            context.close()
            assertFalse(context.isActive)
            verify(listenerContainer).removeMessageListener(owningListener)
            assertEquals(3, removed.size)
            assertSame(owningListener, removed.last())
        } finally {
            assertAll("independent listener unit cleanup",
                { first?.dispose() },
                { second?.dispose() },
                { context.close() })
        }
    }

    private fun controller() = CacheController(
        mock(RedisService::class.java), mock(CacheService::class.java), CacheConfig()
    )

    private fun setField(controller: CacheController, name: String, value: Any) {
        CacheController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
    }
}
