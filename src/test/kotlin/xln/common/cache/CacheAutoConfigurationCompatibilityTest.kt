package xln.common.cache

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.cache.annotation.EnableCaching
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.cache.CacheManager
import org.springframework.cache.annotation.Cacheable
import org.springframework.context.annotation.Configuration
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import xln.common.annotation.XLNCacheable
import xln.common.config.CacheConfig
import xln.common.service.CacheService
import xln.common.service.RedisService
import java.util.concurrent.atomic.AtomicInteger

/** Boot's modular default cache configuration must coexist with the real shared named resolver. */
class CacheAutoConfigurationCompatibilityTest {
    @Configuration(proxyBeanMethods = false)
    @EnableCaching
    class ApplicationCaches

    open class Reads {
        open val customCalls = AtomicInteger()
        open val defaultCalls = AtomicInteger()
        open val monoCalls = AtomicInteger()
        open val fluxCalls = AtomicInteger()

        @XLNCacheable(cacheManagerID = "caffeine")
        @Cacheable(cacheResolver = "xln-CacheResolver", cacheNames = ["owned"], key = "#p0")
        open fun custom(key: String): String = "custom-$key-${customCalls.incrementAndGet()}"

        @Cacheable(cacheNames = ["default-cache"], key = "#p0")
        open fun defaultRead(key: String): String = "default-$key-${defaultCalls.incrementAndGet()}"

        @XLNCacheable(cacheManagerID = "caffeine")
        @Cacheable(cacheResolver = "xln-CacheResolver", cacheNames = ["owned"], key = "'mono-' + #p0")
        open fun mono(key: String): Mono<String> = Mono.defer {
            Mono.just("mono-$key-${monoCalls.incrementAndGet()}")
        }

        @XLNCacheable(cacheManagerID = "caffeine")
        @Cacheable(cacheResolver = "xln-CacheResolver", cacheNames = ["owned"], key = "'flux-' + #p0")
        open fun flux(key: String): Flux<String> = Flux.defer {
            val call = fluxCalls.incrementAndGet()
            Flux.just("first-$key-$call", "second-$key-$call")
        }
    }

    @Test
    fun bootProvidesDefaultManagerWhileSharedNamedResolverRetainsItsOwnedCache() {
        val cacheAutoConfiguration = assertDoesNotThrow<Class<*>> { Class.forName("org.springframework.boot.cache.autoconfigure.CacheAutoConfiguration") }
        ApplicationContextRunner().withUserConfiguration(ApplicationCaches::class.java, CacheService::class.java)
            .withConfiguration(AutoConfigurations.of(cacheAutoConfiguration))
            .withPropertyValues("spring.cache.type=caffeine")
            .withInitializer { it.beanFactory.registerSingleton("redisService", mock(RedisService::class.java)) }
            .withBean(CacheConfig::class.java, java.util.function.Supplier {
                CacheConfig().setCaffeineConfig(mapOf("owned" to CacheConfig.CaffeineConfig().setMaxSize(100)))
            })
            .withBean(Reads::class.java, java.util.function.Supplier { Reads() })
            .run { context ->
                assertNull(context.startupFailure)
                val manager = context.getBean(CacheManager::class.java)
                val shared = context.getBean(CacheService::class.java).getCacheManager("caffeine")
                assertNotSame(manager, shared)
                assertEquals(setOf("owned"), shared.cacheNames.toSet())
                val reads = context.getBean(Reads::class.java)
                assertEquals("custom-key-1", reads.custom("key")); assertEquals("custom-key-1", reads.custom("key"))
                assertEquals("default-key-1", reads.defaultRead("key")); assertEquals("default-key-1", reads.defaultRead("key"))
                assertEquals("custom-key-1", shared.getCache("owned")!!.get("key")!!.get())
                assertEquals("default-key-1", manager.getCache("default-cache")!!.get("key")!!.get())
                assertTrue(context.containsBean("xln-CacheResolver"))
            }
    }

    @Test
    fun sharedNamedCaffeineSupportsReactiveProxiesAndSynchronousNativeAccess() {
        ApplicationContextRunner().withUserConfiguration(ApplicationCaches::class.java, CacheService::class.java)
            .withInitializer { it.beanFactory.registerSingleton("redisService", mock(RedisService::class.java)) }
            .withBean(CacheConfig::class.java, java.util.function.Supplier {
                CacheConfig().setCaffeineConfig(mapOf("owned" to CacheConfig.CaffeineConfig().setMaxSize(100)))
            })
            .withBean(Reads::class.java, java.util.function.Supplier { Reads() })
            .withBean(CacheManager::class.java, java.util.function.Supplier {
                org.springframework.cache.support.NoOpCacheManager()
            })
            .run { context ->
                assertNull(context.startupFailure)
                val reads = context.getBean(Reads::class.java)
                val service = context.getBean(CacheService::class.java)
                val cache = service.getCache("caffeine", "owned")!!
                val timeout = java.time.Duration.ofSeconds(2)
                assertEquals("mono-key-1", reads.mono("key").block(timeout))
                assertEquals("mono-key-1", reads.mono("key").block(timeout))
                assertEquals(1, reads.monoCalls.get())
                assertEquals(listOf("first-key-1", "second-key-1"), reads.flux("key").collectList().block(timeout))
                assertEquals(listOf("first-key-1", "second-key-1"), reads.flux("key").collectList().block(timeout))
                assertEquals(1, reads.fluxCalls.get())
                assertEquals("custom-key-1", reads.custom("key"))
                assertEquals("custom-key-1", reads.custom("key"))
                assertEquals(1, reads.customCalls.get())
                assertEquals("mono-key-1", cache.get("mono-key", String::class.java))
                assertEquals(listOf("first-key-1", "second-key-1"), cache.get("flux-key")!!.get())
                assertInstanceOf(com.github.benmanes.caffeine.cache.Cache::class.java, cache.nativeCache)
                val nativeMap = service.asLocalMap<String, Any>("caffeine", "owned")!!
                assertEquals("custom-key-1", nativeMap["key"])
                cache.put("written", "sync-value")
                assertEquals("sync-value", cache.get("written", String::class.java))
                assertEquals("sync-value", nativeMap["written"])
                cache.evict("mono-key")
                assertEquals("mono-key-2", reads.mono("key").block(timeout))
                cache.clear()
                assertTrue(nativeMap.isEmpty())
                assertEquals(listOf("first-key-2", "second-key-2"), reads.flux("key").collectList().block(timeout))
            }
    }
}
