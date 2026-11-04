package xln.common.r2dbc;

import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Mono;
import xln.common.config.R2DBCConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class R2dbcTransactionContainerTest {

    private static final Duration DATABASE_DEADLINE = Duration.ofSeconds(10);

    @Test
    public void owningFactoryAndTransactionManagerCommitAndRollbackAgainstMysql() throws Exception {
        String namespace = UUID.randomUUID().toString().replace("-", "");
        String database = "r2dbc_fixture_" + namespace;
        String table = "transaction_" + namespace;
        String user = "r2dbc_fixture";
        String password = "synthetic_r2dbc_fixture_password";
        GenericContainer<?> mysql = new GenericContainer<>(DockerImageName.parse("mysql:8.4.7"))
                .withExposedPorts(3306)
                .withEnv("MYSQL_ROOT_PASSWORD", "synthetic_root_fixture_password")
                .withEnv("MYSQL_DATABASE", database)
                .withEnv("MYSQL_USER", user)
                .withEnv("MYSQL_PASSWORD", password)
                .withReuse(false)
                .waitingFor(new WaitAllStrategy()
                        .withStrategy(Wait.forLogMessage(".*MySQL init process done\\. Ready for start up\\..*\\n", 1))
                        .withStrategy(Wait.forListeningPort())
                        .withStrategy(Wait.forSuccessfulCommand(authenticatedReadinessCommand())))
                .withStartupTimeout(Duration.ofSeconds(60));
        try {
            mysql.start();
            assertAuthenticatedReady(mysql);

            String uri = mysqlUri(user, password, mysql.getHost(), mysql.getMappedPort(3306), database);
            try (AnnotationConfigApplicationContext context = createContext(uri)) {
                ConnectionFactory factory = context.getBean(ConnectionFactory.class);
                assertEquals("MySQL", factory.getMetadata().getName(),
                        "The owning factory must expose the maintained native MySQL SPI name");
                R2dbcTransactionManager manager = assertInstanceOf(R2dbcTransactionManager.class,
                        context.getBean(ReactiveTransactionManager.class));
                assertSame(factory, manager.getConnectionFactory(),
                        "The transaction manager must use the factory owned by R2DBCConfig");
                DatabaseClient client = DatabaseClient.create(factory);
                TransactionalOperator transaction = TransactionalOperator.create(manager);
                assertEquals("ready", client.sql("SELECT 'ready' AS ready")
                        .map((row, metadata) -> row.get("ready", String.class)).one().block(DATABASE_DEADLINE));
                assertEmptyTlsCipher(client);
                assertSessionCharacterSetAndCollation(client);

                try {
                    client.sql("CREATE TABLE " + table + " (id INT PRIMARY KEY, payload VARCHAR(80) NOT NULL)")
                            .fetch().rowsUpdated().block(DATABASE_DEADLINE);
                    String unicodePayload = "committed-日本語-🛤️";
                    Long committed = transaction.transactional(client.sql(
                                    "INSERT INTO " + table + " (id, payload) VALUES (:id, :payload)")
                                    .bind("id", 1).bind("payload", unicodePayload)
                                    .fetch().rowsUpdated())
                            .block(DATABASE_DEADLINE);
                    assertEquals(Long.valueOf(1), committed);
                    assertEquals(unicodePayload, client.sql("SELECT payload FROM " + table + " WHERE id = :id")
                            .bind("id", 1).map((row, metadata) -> row.get("payload", String.class))
                            .one().block(DATABASE_DEADLINE));

                    Long unchangedUpdate = client.sql("UPDATE " + table + " SET payload = :payload WHERE id = :id")
                            .bind("payload", unicodePayload).bind("id", 1)
                            .fetch().rowsUpdated().block(DATABASE_DEADLINE);
                    assertEquals(Long.valueOf(1), unchangedUpdate,
                            "An unchanged-value UPDATE must report the matched row");

                    RollbackSignal rollbackSignal = new RollbackSignal();
                    Mono<Void> rollback = client.sql(
                                    "INSERT INTO " + table + " (id, payload) VALUES (:id, :payload)")
                            .bind("id", 2).bind("payload", "rolled_back").fetch().rowsUpdated()
                            .doOnNext(count -> assertEquals(Long.valueOf(1), count))
                            .then(client.sql("SELECT payload FROM " + table + " WHERE id = :id")
                                    .bind("id", 2).map((row, metadata) -> row.get("payload", String.class)).one().single()
                                    .doOnNext(value -> assertEquals("rolled_back", value)))
                            .then(Mono.error(rollbackSignal));
                    RollbackSignal observed = assertThrows(RollbackSignal.class,
                            () -> transaction.transactional(rollback).block(DATABASE_DEADLINE));
                    assertSame(rollbackSignal, observed);
                    assertNull(client.sql("SELECT payload FROM " + table + " WHERE id = :id")
                            .bind("id", 2).map((row, metadata) -> row.get("payload", String.class))
                            .one().block(DATABASE_DEADLINE));
                    assertEquals(unicodePayload, client.sql("SELECT payload FROM " + table + " WHERE id = :id")
                            .bind("id", 1).map((row, metadata) -> row.get("payload", String.class))
                            .one().block(DATABASE_DEADLINE));

                    executableJarCanLoadOwningFactoryAndQueryMysql(uri, password);
                } finally {
                    client.sql("DROP TABLE IF EXISTS " + table).fetch().rowsUpdated().block(DATABASE_DEADLINE);
                }
            }

            var remainingConnections = assertTimeoutPreemptively(DATABASE_DEADLINE,
                    () -> mysql.execInContainer("sh", "-c", "MYSQL_PWD=\"$MYSQL_PASSWORD\" mysql "
                            + "--connect-timeout=2 --protocol=TCP -h127.0.0.1 -u\"$MYSQL_USER\" \"$MYSQL_DATABASE\" "
                            + "--batch --skip-column-names -e 'SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                            + "WHERE ID <> CONNECTION_ID()'"));
            assertEquals(0, remainingConnections.getExitCode());
            assertEquals("0", remainingConnections.getStdout().trim(),
                    "The fixture user must have no surviving database connections after context close");
        } finally {
            mysql.stop();
            assertFalse(mysql.isRunning(), "The manually owned MySQL container must be stopped");
        }
    }

    private static AnnotationConfigApplicationContext createContext(String uri) {
        R2DBCConfig config = new R2DBCConfig();
        ReflectionTestUtils.setField(config, "url", uri);
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(ConnectionFactory.class, config::connectionFactory);
        context.registerBean(ReactiveTransactionManager.class,
                () -> config.reactiveTransactionManager(context.getBean(ConnectionFactory.class)));
        context.refresh();
        return context;
    }

    private static void assertSessionCharacterSetAndCollation(DatabaseClient client) {
        List<String> session = client.sql("SELECT @@character_set_client, @@character_set_connection, "
                        + "@@character_set_results, @@collation_connection")
                .map((row, metadata) -> List.of(row.get(0, String.class), row.get(1, String.class),
                        row.get(2, String.class), row.get(3, String.class)))
                .one().block(DATABASE_DEADLINE);
        assertEquals(List.of("utf8mb4", "utf8mb4", "utf8mb4", "utf8mb4_unicode_ci"), session,
                "The factory session must preserve its UTF-8 and Unicode collation settings");
    }

    static void assertEmptyTlsCipher(DatabaseClient client) {
        String cipher = client.sql("SHOW SESSION STATUS LIKE 'Ssl_cipher'")
                .map((row, metadata) -> row.get(1, String.class)).one().block(DATABASE_DEADLINE);
        assertNotNull(cipher, "MySQL must expose the session TLS cipher status");
        assertTrue(cipher.isEmpty(), "The plaintext MySQL fixture must not negotiate TLS");
    }

    static String authenticatedReadinessCommand() {
        return "MYSQL_PWD=\"$MYSQL_PASSWORD\" mysql --connect-timeout=2 --protocol=TCP -h127.0.0.1 "
                + "-u\"$MYSQL_USER\" \"$MYSQL_DATABASE\" --batch --skip-column-names -e 'SELECT 1'";
    }

    static void assertAuthenticatedReady(GenericContainer<?> mysql) throws Exception {
        var readiness = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> mysql.execInContainer("sh", "-c", authenticatedReadinessCommand()));
        assertEquals(0, readiness.getExitCode(),
                "The isolated MySQL server must accept an authenticated query before testing R2DBC");
        assertEquals("1", readiness.getStdout().trim());
    }

    static String mysqlUri(String user, String password, String host, int port, String database) {
        return "mysql://" + user + ":" + password + "@" + host + ":" + port + "/" + database;
    }

    private static void executableJarCanLoadOwningFactoryAndQueryMysql(String uri, String password) throws Exception {
        String fixture = System.getProperty("xln.r2dbcExecutableFixture");
        assertNotNull(fixture, "The bounded executable compatibility fixture must be configured for integration tests");
        Path output = Files.createTempFile("r2dbc-executable-fixture-", ".log");
        Process process = null;
        try {
            ProcessBuilder processBuilder = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-jar", Path.of(fixture).toAbsolutePath().toString())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile());
            processBuilder.environment().put("XLN_FIXTURE_MYSQL_URL", uri);
            process = processBuilder.start();
            if (!process.waitFor(25, TimeUnit.SECONDS)) {
                process.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(2, TimeUnit.SECONDS);
                }
                fail("The executable R2DBC compatibility fixture exceeded its 25 second deadline");
            }
            String childOutput = redactSensitiveText(Files.readString(output), uri, password);
            assertEquals(0, process.exitValue(),
                    "The executable R2DBC compatibility fixture must exit successfully: " + childOutput);
            assertTrue(childOutput.contains("XLN_R2DBC_EXECUTABLE_OK"),
                    "The executable R2DBC compatibility fixture must emit its completion marker: " + childOutput);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            Files.deleteIfExists(output);
        }
    }

    private static String redactSensitiveText(String output, String uri, String password) {
        String redacted = output.replace(uri, "[redacted MySQL URL]").replace(password, "[redacted password]");
        return redacted.replaceAll("(?i)mysql://[^\\s\\\"'<>]+", "[redacted MySQL URL]");
    }

    private static class RollbackSignal extends RuntimeException {
        private RollbackSignal() {
            super("Synthetic transaction rollback");
        }
    }
}
