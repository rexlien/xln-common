package xln.common.redis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.InOrder;
import org.redisson.api.RedissonReactiveClient;
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.config.ServiceConfig;
import xln.common.service.RedisService;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@Timeout(10)
public class RedisServiceLifecycleTest {

    @Test
    public void initializationLoadsScriptsAndContextCloseDestroysOwnedFactories() throws Exception {
        ServiceConfig config = new ServiceConfig();
        ServiceConfig.RedisScript script = new ServiceConfig.RedisScript();
        script.setName("lifecycle-probe");
        script.setPath("xln/common/redis/lifecycle-probe.lua");
        config.getRedisConfig().setScript(Collections.singletonList(script));
        LettuceConnectionFactory factory = mock(LettuceConnectionFactory.class);
        RedisMessageListenerContainer listener = mock(RedisMessageListenerContainer.class);

        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(CommonAnnotationBeanPostProcessor.class);
            context.registerBean(RedisService.class, () -> new RedisService(config));
            context.refresh();

            RedisService bean = context.getBean(RedisService.class);
            assertNotNull(bean.getScript("lifecycle-probe"));
            assertTrue(bean.getScript("lifecycle-probe").getScriptAsString().contains("return 1"));
            ConcurrentHashMap<String, LettuceConnectionFactory> factories = new ConcurrentHashMap<>();
            factories.put("owned-test-factory", factory);
            ReflectionTestUtils.setField(bean, "connectionFactories", factories);
            ConcurrentHashMap<String, RedisMessageListenerContainer> listeners = new ConcurrentHashMap<>();
            listeners.put("owned-test-listener", listener);
            ReflectionTestUtils.setField(bean, "messageListenerContainers", listeners);
            verify(factory, never()).destroy();
            verify(listener, never()).stop();
            verify(listener, never()).destroy();
        }

        InOrder shutdown = inOrder(listener, factory);
        shutdown.verify(listener).stop();
        shutdown.verify(listener).destroy();
        shutdown.verify(factory).destroy();
    }

    @Test
    public void shutdownAttemptsAllOwnedResourcesWhenListenerDestroyFails() throws Exception {
        RedisService bean = new RedisService(new ServiceConfig());
        RedisMessageListenerContainer failedListener = mock(RedisMessageListenerContainer.class);
        RedisMessageListenerContainer otherListener = mock(RedisMessageListenerContainer.class);
        LettuceConnectionFactory factory = mock(LettuceConnectionFactory.class);
        RedissonReactiveClient redisson = mock(RedissonReactiveClient.class);
        IllegalStateException listenerFailure = new IllegalStateException("synthetic owned listener destruction failure");
        IllegalStateException stopFailure = new IllegalStateException("synthetic owned listener stop failure");
        doThrow(listenerFailure).when(failedListener).destroy();
        doThrow(stopFailure).when(otherListener).stop();

        ConcurrentHashMap<String, RedisMessageListenerContainer> listeners = new ConcurrentHashMap<>();
        listeners.put("failed-listener", failedListener);
        listeners.put("other-listener", otherListener);
        ReflectionTestUtils.setField(bean, "messageListenerContainers", listeners);
        ConcurrentHashMap<String, LettuceConnectionFactory> factories = new ConcurrentHashMap<>();
        factories.put("owned-test-factory", factory);
        ReflectionTestUtils.setField(bean, "connectionFactories", factories);

        Class<?> clientSetType = Class.forName(RedisService.class.getName() + "$RedisClientSet");
        var constructor = clientSetType.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object clientSet = constructor.newInstance();
        ReflectionTestUtils.setField(clientSet, "redisson", redisson);
        ConcurrentHashMap<String, Object> clientSets = new ConcurrentHashMap<>();
        clientSets.put("owned-redisson", clientSet);
        ReflectionTestUtils.setField(bean, "redisClientSets", clientSets);

        // Spring may log destruction callback failures; direct invocation preserves the failure assertion.
        RuntimeException observed = assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertThrows(RuntimeException.class, () -> ReflectionTestUtils.invokeMethod(bean, "destroy")));
        for (Exception original : Arrays.asList(listenerFailure, stopFailure)) {
            assertTrue(observed == original || observed.getCause() == original
                            || Arrays.asList(observed.getSuppressed()).contains(original),
                    "Each original resource failure must remain visible regardless of listener traversal order");
        }
        verify(failedListener).stop();
        verify(failedListener).destroy();
        verify(otherListener).stop();
        verify(otherListener).destroy();
        verify(redisson).shutdown();
        verify(factory).destroy();
    }
}
