package xln.common.aspect;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.Configuration;
import xln.common.annotation.AspectField;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

@Timeout(10)
public class ConfigBeanPostProcessorCompatibilityTest {

    @Test
    public void inheritedAspectFieldsStillInvokeBeanAccessors() {
        SyntheticConfiguration bean = new SyntheticConfiguration();

        assertSame(bean, new ConfigBeanPostProcessor().postProcessAfterInitialization(bean, "synthetic"));
        assertEquals(1, bean.setterCalls);
        assertEquals("synthetic-value", bean.getEndpoint());
    }

    public static class ParentConfiguration {
        @AspectField
        private String endpoint = "synthetic-value";
        int setterCalls;

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            setterCalls++;
            this.endpoint = endpoint;
        }
    }

    @Configuration
    public static class SyntheticConfiguration extends ParentConfiguration {
    }
}
