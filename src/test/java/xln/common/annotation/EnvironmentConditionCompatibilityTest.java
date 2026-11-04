package xln.common.annotation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.core.type.StandardMethodMetadata;
import org.springframework.core.type.classreading.SimpleMetadataReaderFactory;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
public class EnvironmentConditionCompatibilityTest {

    @Test
    public void disabledGateAllowsClass() throws Exception {
        probe(false, null, true, false);
        probe(false, "false", true, false);
        probe(false, "true", true, false);
    }

    @Test
    public void enabledGateKeepsOrdinaryScannedClassesAllowed() throws Exception {
        probe(true, null, true, false);
        probe(true, "false", true, false);
        probe(true, "true", true, false);
    }

    @Test
    public void enabledGateLeavesMethodMetadataAllowed() throws Exception {
        probe(true, null, true, true);
    }

    private void probe(boolean enabled, String classSwitch, boolean expected, boolean method) throws Exception {
        var paths = new LinkedHashSet<String>();
        paths.add(System.getProperty("java.class.path"));
        for (ClassLoader loader = getClass().getClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urlLoader) {
                for (var url : urlLoader.getURLs()) {
                    paths.add(Path.of(url.toURI()).toString());
                }
            }
        }
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", String.join(File.pathSeparator, paths), getClass().getName(),
                Boolean.toString(expected), Boolean.toString(method));
        builder.environment().put("XLN_ENVCOND_ENABLE", Boolean.toString(enabled));
        builder.environment().remove(getClass().getName());
        if (classSwitch != null) {
            builder.environment().put(getClass().getName(), classSwitch);
        }
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "environment probe exceeded deadline");
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(2, TimeUnit.SECONDS), "environment probe failed to stop");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        boolean expected = Boolean.parseBoolean(args[0]);
        EnvironmentCondition condition = new EnvironmentCondition();
        if (Boolean.parseBoolean(args[1])) {
            var metadata = new StandardMethodMetadata(EnvironmentConditionCompatibilityTest.class
                    .getDeclaredMethod("disabledGateAllowsClass"));
            if (condition.matches(null, metadata) != expected) {
                throw new AssertionError("method metadata condition changed");
            }
        } else {
            var metadata = new SimpleMetadataReaderFactory()
                    .getMetadataReader(EnvironmentConditionCompatibilityTest.class.getName()).getAnnotationMetadata();
            if (condition.matches(null, metadata) != expected) {
                throw new AssertionError("class metadata condition changed");
            }
            if (condition.matches(null, AnnotationMetadata.introspect(EnvironmentConditionCompatibilityTest.class))
                    != true) {
                throw new AssertionError("reflection metadata no longer bypasses the environment gate");
            }
        }
    }
}
