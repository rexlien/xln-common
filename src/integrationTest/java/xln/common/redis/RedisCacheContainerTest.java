package xln.common.redis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.support.NullValue;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Mono;
import xln.common.annotation.ReactiveCacheable;
import xln.common.annotation.XLNCacheable;
import xln.common.cache.CacheExpressionEvaluator;
import xln.common.cache.ReactiveCacheAspect;
import xln.common.cache.ReactiveRedisCache;
import xln.common.config.CacheConfig;
import xln.common.config.ServiceConfig;
import xln.common.service.CacheService;
import xln.common.service.RedisService;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 90, unit = TimeUnit.SECONDS)
public class RedisCacheContainerTest {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheContainerTest.class);
    private static final Duration COMMAND_DEADLINE = Duration.ofSeconds(10);
    private static final int TTL_MILLIS = 5000;
    // Annotation identifiers are constants, confined to a fresh context for every test.
    private static final String ASPECT_CACHE = "reactive-aspect-cache";
    private static final String LOCAL_CACHE = "local-annotation-cache";

    @Test
    public void configuredReactiveCachePreservesNullMarkersAndEffectiveTtl() throws Exception {
        try (RedisFixture fixture = new RedisFixture(false)) {
            var allowed = fixture.cache(fixture.nullAllowedCache);
            var denied = fixture.cache(fixture.nullDeniedCache);
            String valueKey = fixture.key("value");
            String markerKey = fixture.key("null-marker");
            String deniedKey = fixture.key("null-denied");

            assertEquals("cache-\u96ea", allowed.putReactive(valueKey, "cache-\u96ea").block(COMMAND_DEADLINE));
            assertEquals("cache-\u96ea", allowed.getReactive(valueKey).block(COMMAND_DEADLINE));
            assertNotNull(fixture.rawValue(valueKey));
            fixture.assertFiniteTtl(valueKey, TTL_MILLIS);

            assertNull(allowed.putReactive(markerKey, null).block(COMMAND_DEADLINE));
            assertNull(allowed.getReactive(markerKey).block(COMMAND_DEADLINE));
            fixture.assertNullMarker(markerKey);
            fixture.assertFiniteTtl(markerKey, TTL_MILLIS);

            assertNull(denied.putReactive(deniedKey, null).block(COMMAND_DEADLINE));
            assertNull(denied.getReactive(deniedKey).block(COMMAND_DEADLINE));
            assertNull(fixture.rawValue(deniedKey), "Disallowed reactive null must not create a key");
            await("configured Redis cache values and null markers expire",
                    () -> fixture.rawValue(valueKey) == null && fixture.rawValue(markerKey) == null);
            assertNull(allowed.getReactive(valueKey).block(COMMAND_DEADLINE));
            assertNull(allowed.getReactive(markerKey).block(COMMAND_DEADLINE));
        }
    }

    @Test
    public void configuredReactiveCachePutIfAbsentRetainsFirstValue() throws Exception {
        try (RedisFixture fixture = new RedisFixture(false)) {
            var allowed = fixture.cache(fixture.nullAllowedCache);
            var denied = fixture.cache(fixture.nullDeniedCache);
            String valueKey = fixture.key("absent-value");
            String markerKey = fixture.key("absent-null-marker");
            String deniedKey = fixture.key("absent-null-denied");

            assertTrue(subscribePutIfAbsent(allowed, valueKey, "first"));
            assertFalse(subscribePutIfAbsent(allowed, valueKey, "second"));
            assertEquals("first", allowed.getReactive(valueKey).block(COMMAND_DEADLINE));
            fixture.assertFiniteTtl(valueKey, TTL_MILLIS);

            assertTrue(subscribePutIfAbsent(allowed, markerKey, null));
            assertFalse(subscribePutIfAbsent(allowed, markerKey, "replacement"));
            assertNull(allowed.getReactive(markerKey).block(COMMAND_DEADLINE));
            fixture.assertNullMarker(markerKey);
            fixture.assertFiniteTtl(markerKey, TTL_MILLIS);
            assertFalse(subscribePutIfAbsent(denied, deniedKey, null));
            assertNull(fixture.rawValue(deniedKey));
        }
    }

    @Test
    public void reactiveCacheAspectLoadsOnceAndReloadsAfterExpiry() throws Exception {
        try (RedisFixture fixture = new RedisFixture(true)) {
            var loader = fixture.context.getBean(ReactiveLoader.class);
            String key = fixture.key("aspect");
            assertEquals("reactive-1", loader.load(key).block(COMMAND_DEADLINE));
            assertEquals("reactive-1", loader.load(key).block(COMMAND_DEADLINE));
            assertEquals(1, loader.invocations());
            assertEquals("reactive-1", fixture.cache(ASPECT_CACHE).getReactive(key).block(COMMAND_DEADLINE));
            assertEquals("\"reactive-1\"", new String(fixture.rawValue(key), StandardCharsets.UTF_8));
            fixture.assertFiniteTtl(key, TTL_MILLIS);

            await("reactive aspect entry expires in the actual Redis server", () -> fixture.rawValue(key) == null);
            assertEquals("reactive-2", loader.load(key).block(COMMAND_DEADLINE));
            assertEquals(2, loader.invocations());
            assertEquals("reactive-2", fixture.cache(ASPECT_CACHE).getReactive(key).block(COMMAND_DEADLINE));
            fixture.assertFiniteTtl(key, TTL_MILLIS);
        }
    }

    @Test
    public void caffeineAnnotationsLoadOnceExposeNativeMapAndBoundSize() throws Exception {
        try (RedisFixture fixture = new RedisFixture(false)) {
            var loader = fixture.context.getBean(LocalLoader.class);
            String firstKey = fixture.key("local-first");
            String secondKey = fixture.key("local-second");
            String first = loader.load(firstKey);
            assertEquals(first, loader.load(firstKey));
            assertEquals(1, loader.invocations());
            Cache cache = fixture.caches.getCache(CacheService.CAFFEINE_CACHE_MANAGER_NAME, LOCAL_CACHE);
            assertNotNull(cache);
            assertEquals(first, cache.get(firstKey, String.class));
            Map<String, String> local = fixture.caches.asLocalMap(CacheService.CAFFEINE_CACHE_MANAGER_NAME, LOCAL_CACHE);
            assertNotNull(local);
            assertEquals(first, local.get(firstKey));

            String second = loader.load(secondKey);
            assertEquals(2, loader.invocations());
            var nativeCache = assertInstanceOf(com.github.benmanes.caffeine.cache.Cache.class, cache.getNativeCache());
            nativeCache.cleanUp();
            assertTrue(nativeCache.estimatedSize() > 0 && nativeCache.estimatedSize() <= 1);
            assertFalse(local.isEmpty());
            assertTrue(local.size() <= 1);
            local.forEach((key, value) -> {
                assertTrue(Set.of(firstKey, secondKey).contains(key));
                assertEquals(key.equals(firstKey) ? first : second, value);
            });
        }
    }

    @Test
    public void synchronousCacheAndPrefixEvictionRemainExplicitBaselineLimitations() throws Exception {
        try (RedisFixture fixture = new RedisFixture(true, true)) {
            ReactiveRedisCache cache = fixture.cache(ASPECT_CACHE);
            String key = fixture.key("baseline-sync");
            String missingKey = fixture.key("baseline-loader");
            AtomicInteger calls = new AtomicInteger();

            assertEquals("baseline-value", cache.putReactive(key, "baseline-value").block(COMMAND_DEADLINE));
            assertEquals("\"baseline-value\"", new String(fixture.rawValue(key), StandardCharsets.UTF_8));
            assertNull(fixture.rawValue(ASPECT_CACHE + "::" + key),
                    "The existing reactive cache does not apply its configured prefix");
            assertThrows(IllegalStateException.class, () -> cache.get(key, String.class),
                    "The existing synchronous typed API sees a Mono, rather than the cached String");
            Object loaded = cache.get(missingKey, () -> {
                calls.incrementAndGet();
                return (Object) "loader-value";
            });
            assertNull(assertInstanceOf(Mono.class, loaded).block(COMMAND_DEADLINE));
            assertEquals(0, calls.get(), "The existing synchronous callable API bypasses its loader");
            assertNull(fixture.rawValue(missingKey));

            SyncRedisLoader proxy = fixture.context.getBean(SyncRedisLoader.class);
            assertThrows(ClassCastException.class, () -> proxy.load(key));
            assertEquals(0, proxy.invocations(), "A synchronous annotation hit returns the existing Mono");

            cache.evict(key);
            assertFalse(cache.evictIfPresent(key));
            cache.clear();
            assertFalse(cache.invalidate());
            assertEquals("baseline-value", cache.getReactive(key).block(COMMAND_DEADLINE),
                    "The existing synchronous eviction and clear methods do not remove stored data");
        }
    }

    private static boolean subscribePutIfAbsent(ReactiveRedisCache cache, String key, Object value) {
        Cache.ValueWrapper wrapper = cache.putIfAbsent(key, value);
        assertNotNull(wrapper);
        // This owning API returns an insertion-result Mono, not Spring's previous-value convention.
        Mono<?> result = assertInstanceOf(Mono.class, wrapper.get());
        return assertInstanceOf(Boolean.class, result.block(COMMAND_DEADLINE));
    }

    private static void await(String phase, BooleanSupplier condition) {
        log.info("Waiting for {}", phase);
        long deadline = System.nanoTime() + COMMAND_DEADLINE.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                log.info("Observed {}", phase);
                return;
            }
            assertFalse(Thread.currentThread().isInterrupted(), "Interrupted while waiting for " + phase);
            LockSupport.parkNanos(Duration.ofMillis(25).toNanos());
        }
        fail("Deadline exceeded while waiting for " + phase);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    public static class AspectConfiguration { }

    public static class ReactiveLoader {
        private final AtomicInteger calls = new AtomicInteger();

        @ReactiveCacheable(cacheManagerID = ASPECT_CACHE, cacheName = ASPECT_CACHE, cacheKey = "#p0")
        public Mono<String> load(String key) {
            return Mono.fromSupplier(() -> "reactive-" + calls.incrementAndGet());
        }

        public int invocations() {
            return calls.get();
        }
    }

    public static class LocalLoader {
        private final AtomicInteger calls = new AtomicInteger();

        @XLNCacheable(cacheManagerID = CacheService.CAFFEINE_CACHE_MANAGER_NAME)
        @org.springframework.cache.annotation.Cacheable(cacheNames = LOCAL_CACHE,
                cacheResolver = "xln-CacheResolver", key = "#p0")
        public String load(String key) {
            return "local-" + calls.incrementAndGet();
        }

        public int invocations() {
            return calls.get();
        }
    }

    public static class SyncRedisLoader {
        private final AtomicInteger calls = new AtomicInteger();

        @XLNCacheable(cacheManagerID = ASPECT_CACHE)
        @org.springframework.cache.annotation.Cacheable(cacheNames = ASPECT_CACHE,
                cacheResolver = "xln-CacheResolver", key = "#p0")
        public String load(String key) {
            return "sync-" + calls.incrementAndGet();
        }

        public int invocations() {
            return calls.get();
        }
    }

    private static class RedisFixture implements AutoCloseable {
        private final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:8.2.2-alpine"))
                .withExposedPorts(6379).withReuse(false)
                .waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofSeconds(30));
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final String prefix = "cache:" + UUID.randomUUID() + ":";
        private final String serverName = prefix + "server";
        private final String nullAllowedCache = prefix + "null-allowed";
        private final String nullDeniedCache = prefix + "null-denied";
        private final List<byte[]> keys = new ArrayList<>();
        private RedisService service;
        private CacheService caches;
        private LettuceConnectionFactory factory;
        private RedisConnection raw;
        private final boolean addPrefix;

        private RedisFixture(boolean aspect) throws IOException {
            this(aspect, false);
        }

        private RedisFixture(boolean aspect, boolean addPrefix) throws IOException {
            this.addPrefix = addPrefix;
            try {
                log.info("Starting private Redis for cache contract {}", prefix);
                redis.start();
                assertIndependentPing();
                var server = new ServiceConfig.RedisServerConfig();
                server.setType(ServiceConfig.RedisServerConfig.RedisType.SINGLE);
                server.setURI(List.of("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379)));
                var serviceConfig = new ServiceConfig();
                serviceConfig.getRedisConfig().setRedisServerConfigs(Map.of(serverName, server));
                var config = new CacheConfig();
                var redisCaches = new LinkedHashMap<String, CacheConfig.RedisCacheConfig>();
                redisCaches.put(nullAllowedCache, redisCacheConfig(true));
                redisCaches.put(nullDeniedCache, redisCacheConfig(false));
                if (aspect) {
                    redisCaches.put(ASPECT_CACHE, redisCacheConfig(false));
                }
                config.setRedisCacheConfig(redisCaches);
                config.setCaffeineConfig(Map.of(LOCAL_CACHE, new CacheConfig.CaffeineConfig().setMaxSize(1)));
                context.registerBean(CacheConfig.class, () -> config);
                context.registerBean(RedisService.class, () -> service = new RedisService(serviceConfig));
                context.registerBean(CacheService.class);
                context.registerBean("owning-caffeine-manager", CacheManager.class,
                        () -> context.getBean(CacheService.class).getCacheManager(CacheService.CAFFEINE_CACHE_MANAGER_NAME));
                context.registerBean(LocalLoader.class);
                if (aspect) {
                    context.register(AspectConfiguration.class, ReactiveCacheAspect.class,
                            CacheExpressionEvaluator.class, ReactiveLoader.class, SyncRedisLoader.class);
                }
                assertTimeoutPreemptively(COMMAND_DEADLINE, context::refresh);
                service = context.getBean(RedisService.class);
                caches = context.getBean(CacheService.class);
                factory = service.getConnectionFactory(serverName);
                assertNotNull(factory);
                raw = assertTimeoutPreemptively(COMMAND_DEADLINE, () -> factory.getConnection());
                assertEquals("PONG", assertTimeoutPreemptively(COMMAND_DEADLINE, () -> raw.ping()));
                log.info("Owning Redis and cache context ready for {}", prefix);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    close();
                } catch (Throwable cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private CacheConfig.RedisCacheConfig redisCacheConfig(boolean nullAllowed) {
            return new CacheConfig.RedisCacheConfig().setRedisServerName(serverName).setTtl(TTL_MILLIS)
                    .setAddPrefix(addPrefix).setCacheWhenNull(nullAllowed);
        }

        private void assertIndependentPing() throws IOException {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(redis.getHost(), redis.getMappedPort(6379)), 2000);
                socket.setSoTimeout(2000);
                socket.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                var response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                assertEquals("+PONG", response.readLine(), "Private Redis must be healthy before owning cache setup");
            }
        }

        private String key(String suffix) {
            String key = prefix + suffix;
            keys.add(key.getBytes(StandardCharsets.UTF_8));
            return key;
        }

        private ReactiveRedisCache cache(String name) {
            assertNotNull(caches.getCacheManager(name));
            return assertInstanceOf(ReactiveRedisCache.class, caches.getCache(name, name));
        }

        private byte[] rawValue(String key) {
            return assertTimeoutPreemptively(COMMAND_DEADLINE,
                    () -> raw.stringCommands().get(key.getBytes(StandardCharsets.UTF_8)));
        }

        private void assertFiniteTtl(String key, int maximum) {
            Long ttl = assertTimeoutPreemptively(COMMAND_DEADLINE,
                    () -> raw.keyCommands().pTtl(key.getBytes(StandardCharsets.UTF_8)));
            assertNotNull(ttl);
            assertTrue(ttl > 0 && ttl <= maximum, "Effective PTTL must be finite and within configured TTL: " + ttl);
        }

        private void assertNullMarker(String key) {
            byte[] bytes = rawValue(key);
            assertNotNull(bytes);
            assertTrue(new String(bytes, StandardCharsets.UTF_8).contains(NullValue.class.getName()));
            assertInstanceOf(NullValue.class,
                    service.getReactiveTemplate(serverName, Object.class).opsForValue().get(key).block(COMMAND_DEADLINE));
        }

        @Override
        public void close() {
            log.info("Cleaning private Redis cache fixture {}", prefix);
            assertAll("independent cache Redis cleanup",
                    () -> {
                        if (factory == null && service != null) {
                            factory = service.getConnectionFactory(serverName);
                        }
                    },
                    () -> {
                        if (raw != null && !keys.isEmpty()) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE,
                                    () -> raw.keyCommands().del(keys.toArray(new byte[0][])));
                        }
                    },
                    () -> {
                        if (raw != null) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE, raw::close);
                        }
                    },
                    () -> assertTimeoutPreemptively(COMMAND_DEADLINE, context::close),
                    () -> assertFalse(context.isActive()),
                    () -> {
                        if (factory != null) {
                            assertFalse(factory.isRunning(), "Owning context must stop its real Redis factory");
                        }
                    },
                    () -> {
                        if (factory != null) {
                            assertTimeoutPreemptively(COMMAND_DEADLINE, factory::destroy);
                        }
                    },
                    () -> assertTimeoutPreemptively(Duration.ofSeconds(15), redis::stop),
                    () -> assertFalse(redis.isRunning(), "Private Redis container must stop"));
        }
    }
}
