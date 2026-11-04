package xln.common.log;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.status.Status;
import net.logstash.logback.marker.Markers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
public class LogbackCompatibilityTest {

    @TempDir
    Path directory;

    @Test
    public void includedAppenderRetainsStructuredMarkersAndThreshold() throws Exception {
        LoggerContext context = configure();
        try {
            var logger = context.getLogger("xln.synthetic.logging");
            logger.debug("ordinary debug is filtered");
            logger.trace(Markers.appendEntries(Map.of("@es_index", "synthetic-index",
                    "body", Map.of("name", "sample", "count", 7))), "structured trace");
            logger.info("ordinary info");
        } finally {
            context.stop();
        }

        var lines = Files.readAllLines(logFile());
        assertEquals(2, lines.size());
        var mapper = JsonMapper.builder().build();
        var structured = mapper.readTree(lines.get(0));
        assertEquals("TRACE", structured.get("level").asText());
        assertEquals("structured trace", structured.get("message").asText());
        assertEquals("synthetic-index", structured.get("@es_index").asText());
        assertEquals("sample", structured.get("body").get("name").asText());
        assertEquals(7, structured.get("body").get("count").asInt());
        assertEquals("ordinary info", mapper.readTree(lines.get(1)).get("message").asText());
    }

    @Test
    public void encoderRetainsContextMetadataAndThrowable() throws Exception {
        LoggerContext context = configure();
        try {
            context.getLogger("xln.synthetic.logging").error("synthetic failure",
                    new IllegalStateException("synthetic cause"));
        } finally {
            context.stop();
        }

        var lines = Files.readAllLines(logFile());
        assertEquals(1, lines.size());
        var event = JsonMapper.builder().build().readTree(lines.get(0));
        assertEquals("synthetic-app", event.get("xln.app").asText());
        assertEquals("synthetic-phase", event.get("xln.phase").asText());
        assertEquals("ERROR", event.get("level").asText());
        assertEquals("synthetic failure", event.get("message").asText());
        assertTrue(event.get("stack_trace").asText().contains("IllegalStateException: synthetic cause"));
    }

    private LoggerContext configure() throws Exception {
        LoggerContext context = new LoggerContext();
        try {
            context.setMDCAdapter(new LogbackMDCAdapter());
            context.putProperty("LOG_FILE", directory.resolve("application").toString());
            context.putProperty("XLN_LOGSTASH_LEVEL", "INFO");
            context.putProperty("XLN_K8S_NS", "namespace");
            context.putProperty("XLN_K8S_POD", "pod");
            context.putProperty("XLN_K8S_CONT_NAME", "container");
            context.putProperty("XLN_K8S_CONT_ID", "id");
            context.putProperty("xln.app", "synthetic-app");
            context.putProperty("xln.phase", "synthetic-phase");
            var configurator = new JoranConfigurator();
            configurator.setContext(context);
            String configuration = """
                    <configuration>
                        <include resource="logback/logStashAppender.xml"/>
                        <root level="INFO"><appender-ref ref="LOGSTASH-FILE"/></root>
                    </configuration>
                    """;
            try (var input = new ByteArrayInputStream(configuration.getBytes(StandardCharsets.UTF_8))) {
                configurator.doConfigure(input);
            }
            assertTrue(context.getStatusManager().getCopyOfStatusList().stream()
                            .noneMatch(status -> status.getLevel() == Status.ERROR),
                    () -> "Logback configuration errors: " + context.getStatusManager().getCopyOfStatusList());
            return context;
        } catch (Exception | AssertionError failure) {
            context.stop();
            throw failure;
        }
    }

    private Path logFile() {
        return directory.resolve("application.namespace.pod.container.id.logstash");
    }
}
