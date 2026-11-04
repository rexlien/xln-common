package xln.common.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.cache.Cache;
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.config.CacheConfig;
import xln.common.service.CacheService;
import xln.common.service.RedisService;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@Timeout(10)
public class CacheServiceLifecycleTest {

    @Test
    public void initializationMakesConfiguredLocalCachesUsable() {
        CacheConfig config = new CacheConfig().setCaffeineConfig(Collections.singletonMap(
                "lifecycle-cache", new CacheConfig.CaffeineConfig().setMaxSize(4)));
        RedisService redis = mock(RedisService.class);

        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(CommonAnnotationBeanPostProcessor.class);
            context.registerBean(CacheService.class, () -> {
                CacheService bean = new CacheService();
                ReflectionTestUtils.setField(bean, "cacheConfig", config);
                ReflectionTestUtils.setField(bean, "redisService", redis);
                return bean;
            });
            context.refresh();

            CacheService bean = context.getBean(CacheService.class);
            Cache cache = bean.getCache(CacheService.CAFFEINE_CACHE_MANAGER_NAME, "lifecycle-cache");
            assertNotNull(cache);
            cache.put("key", "value");
            assertEquals("value", cache.get("key", String.class));
            assertEquals("value", bean.asLocalMap(CacheService.CAFFEINE_CACHE_MANAGER_NAME,
                    "lifecycle-cache").get("key"));
            verifyNoInteractions(redis);
        }
    }
}
