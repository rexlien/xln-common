package xln.common.context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.Context;
import xln.common.config.CommonConfig;
import xln.common.config.ServiceConfig;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(10)
public class ContextLifecycleTest {

    @Test
    public void initializationLoadsConfiguredResourcesInTheOwningContext() {
        ServiceConfig serviceConfig = mock(ServiceConfig.class);
        when(serviceConfig.getResourcePath()).thenReturn(Collections.emptyList());
        CommonConfig commonConfig = new CommonConfig().setAppName("lifecycle-test");

        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().setActiveProfiles("test");
            context.registerBean(CommonAnnotationBeanPostProcessor.class);
            context.registerBean(Context.class, () -> {
                Context bean = new Context(commonConfig);
                ReflectionTestUtils.setField(bean, "context", context);
                ReflectionTestUtils.setField(bean, "serviceConfig", serviceConfig);
                return bean;
            });
            context.refresh();

            verify(serviceConfig).getResourcePath();
            Context bean = context.getBean(Context.class);
            assertTrue(bean.isTestEnv());
            assertEquals("test", bean.getPhase());
            assertEquals("lifecycle-test", bean.getServiceName());
        }
    }
}
