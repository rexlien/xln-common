package xln.common.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.cache.support.NullValue;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(10)
public class ReactiveRedisCacheTtlCompatibilityTest {

    @Test
    public void fixedTtlAppliesToAllExistingWritePaths() {
        Duration ttl = Duration.ofSeconds(23);
        var operations = operations();
        var template = template(operations);
        var config = RedisCacheConfiguration.defaultCacheConfig().entryTtl(ttl);
        var cache = new ReactiveRedisCache("synthetic", template, config, true);

        cache.put("key", "value");
        assertEquals(true, ((Mono<?>) cache.putIfAbsent("key", "value").get()).block(Duration.ofSeconds(1)));
        assertEquals("value", cache.putReactive("key", "value").block(Duration.ofSeconds(1)));
        var nonNullCache = new ReactiveRedisCache("synthetic", template, config, false);
        assertEquals("value", nonNullCache.putReactive("key", "value").block(Duration.ofSeconds(1)));

        verify(operations, times(3)).set("key", "value", ttl);
        verify(operations).setIfAbsent("key", "value", ttl);
    }

    @Test
    public void ttlFunctionSeesOriginalNullWhileStorageRetainsNullMarker() {
        Duration ttl = Duration.ofSeconds(37);
        List<Object> seenKeys = new ArrayList<>();
        List<Object> seenValues = new ArrayList<>();
        var config = RedisCacheConfiguration.defaultCacheConfig().entryTtl((key, value) -> {
            seenKeys.add(key);
            seenValues.add(value);
            return ttl;
        });
        var operations = operations();
        var cache = new ReactiveRedisCache("synthetic", template(operations), config, true);

        cache.put("nullable", null);
        assertEquals(true, ((Mono<?>) cache.putIfAbsent("nullable", null).get()).block(Duration.ofSeconds(1)));
        assertNull(cache.putReactive("nullable", null).block(Duration.ofSeconds(1)));

        assertEquals(List.of("nullable", "nullable", "nullable"), seenKeys);
        assertEquals(3, seenValues.size());
        seenValues.forEach(org.junit.jupiter.api.Assertions::assertNull);
        verify(operations, times(2)).set("nullable", NullValue.INSTANCE, ttl);
        verify(operations).setIfAbsent("nullable", NullValue.INSTANCE, ttl);
    }

    private ReactiveValueOperations<String, Object> operations() {
        ReactiveValueOperations<String, Object> operations = mock(ReactiveValueOperations.class);
        when(operations.set(anyString(), any(), any(Duration.class))).thenReturn(Mono.just(true));
        when(operations.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(Mono.just(true));
        return operations;
    }

    private ReactiveRedisTemplate<String, Object> template(ReactiveValueOperations<String, Object> operations) {
        ReactiveRedisTemplate<String, Object> template = mock(ReactiveRedisTemplate.class);
        when(template.opsForValue()).thenReturn(operations);
        return template;
    }
}
