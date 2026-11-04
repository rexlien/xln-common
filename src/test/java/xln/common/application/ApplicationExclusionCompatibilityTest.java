package xln.common.application;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurationImportSelector;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.mock.env.MockEnvironment;
import xln.main.XLNApplication;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
public class ApplicationExclusionCompatibilityTest {

    @Test
    public void optionalQuartzExclusionRetainsMongoExclusionsWithoutLoadingApplication() {
        String quartz = "org.springframework.boot.quartz.autoconfigure.QuartzAutoConfiguration";
        var annotation = XLNApplication.class.getAnnotation(SpringBootApplication.class);
        assertTrue(Arrays.asList(annotation.excludeName()).contains(quartz));
        var excluded = Arrays.stream(annotation.exclude()).map(Class::getName).toList();
        assertTrue(excluded.contains("org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration"));
        assertTrue(excluded.contains("org.springframework.boot.mongodb.autoconfigure.MongoReactiveAutoConfiguration"));
        assertTrue(excluded.contains("org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration"));

        var selector = new AutoConfigurationImportSelector();
        selector.setBeanFactory(new DefaultListableBeanFactory());
        selector.setBeanClassLoader(getClass().getClassLoader());
        selector.setEnvironment(new MockEnvironment());
        selector.setResourceLoader(new DefaultResourceLoader(getClass().getClassLoader()));
        var imports = Arrays.asList(selector.selectImports(AnnotationMetadata.introspect(XLNApplication.class)));
        assertFalse(imports.isEmpty());
        assertFalse(imports.contains(quartz));
        assertTrue(imports.stream().noneMatch(excluded::contains));
    }
}
