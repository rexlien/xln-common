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
import reactor.core.publisher.Mono;
import xln.common.config.R2DBCConfig;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 150, unit = TimeUnit.SECONDS)
public class R2dbcMysqlBetaTransactionContainerTest {

    private static final Duration DATABASE_DEADLINE = Duration.ofSeconds(10);

    @Test
    public void mysql8028OwnsUrlBindingsRowsCommitRollbackCancellationAndCleanup() throws Exception {
        String namespace = UUID.randomUUID().toString().replace("-", "");
        String table = "transaction_" + namespace;
        try (var mysql = R2dbcMysqlBetaTlsContainerTest.MysqlFixture.start("r2dbc_beta_" + namespace,
                null, null, null, false, false)) {
            String uri = mysql.urlWithDefaultSsl();
            try (AnnotationConfigApplicationContext context = context("jdbc:" + uri)) {
                ConnectionFactory factory = context.getBean(ConnectionFactory.class);
                assertEquals("MySQL", factory.getMetadata().getName());
                R2dbcTransactionManager manager = assertInstanceOf(R2dbcTransactionManager.class,
                        context.getBean(ReactiveTransactionManager.class));
                assertSame(factory, manager.getConnectionFactory());
                DatabaseClient client = DatabaseClient.create(factory);
                TransactionalOperator transaction = TransactionalOperator.create(manager);
                assertEquals("8.0.28", client.sql("SELECT VERSION() AS version")
                        .map((row, metadata) -> row.get("version", String.class)).one().block(DATABASE_DEADLINE));
                R2dbcTransactionContainerTest.assertEmptyTlsCipher(client);
                assertEquals(List.of("utf8mb4", "utf8mb4", "utf8mb4", "utf8mb4_unicode_ci"),
                        client.sql("SELECT @@character_set_client, @@character_set_connection, "
                                        + "@@character_set_results, @@collation_connection")
                                .map((row, metadata) -> List.of(row.get(0, String.class), row.get(1, String.class),
                                        row.get(2, String.class), row.get(3, String.class)))
                                .one().block(DATABASE_DEADLINE));

                try {
                    client.sql("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, payload VARCHAR(80) NOT NULL, "
                                    + "amount DECIMAL(12,2), active BOOLEAN, occurred DATETIME(6), "
                                    + "data VARBINARY(8), optional VARCHAR(20))")
                            .fetch().rowsUpdated().block(DATABASE_DEADLINE);
                    String unicode = "committed-日本語-🛤️";
                    BigDecimal amount = new BigDecimal("123456.78");
                    LocalDateTime occurred = LocalDateTime.of(2026, 11, 3, 14, 45, 12, 123456000);
                    byte[] bytes = {0, 1, (byte) 0x80, (byte) 0xff};
                    assertEquals(Long.valueOf(1), transaction.transactional(client.sql("INSERT INTO " + table
                                            + " (id, payload, amount, active, occurred, data, optional) "
                                            + "VALUES (:id, :payload, :amount, :active, :occurred, :data, :optional)")
                                    .bind("id", 2147483648L).bind("payload", unicode).bind("amount", amount)
                                    .bind("active", true).bind("occurred", occurred).bind("data", bytes)
                                    .bindNull("optional", String.class).fetch().rowsUpdated())
                            .block(DATABASE_DEADLINE));
                    StoredRow restored = client.sql("SELECT * FROM " + table + " WHERE id = :id")
                            .bind("id", 2147483648L)
                            .map((row, metadata) -> new StoredRow(row.get("id", Long.class),
                                    row.get("payload", String.class), row.get("amount", BigDecimal.class),
                                    row.get("active", Boolean.class), row.get("occurred", LocalDateTime.class),
                                    row.get("data", byte[].class), row.get("optional", String.class)))
                            .one().block(DATABASE_DEADLINE);
                    assertNotNull(restored);
                    assertEquals(2147483648L, restored.id());
                    assertEquals(unicode, restored.payload());
                    assertEquals(amount, restored.amount());
                    assertEquals(Boolean.TRUE, restored.active());
                    assertEquals(occurred, restored.occurred());
                    assertArrayEquals(bytes, restored.data());
                    assertNull(restored.optional());
                    assertEquals(Long.valueOf(1), client.sql("UPDATE " + table + " SET payload=:payload WHERE id=:id")
                            .bind("payload", unicode).bind("id", 2147483648L)
                            .fetch().rowsUpdated().block(DATABASE_DEADLINE),
                            "An unchanged-value UPDATE must preserve matched-row counts on the exact beta patch");

                    RollbackSignal expected = new RollbackSignal();
                    Mono<Void> rollback = client.sql("INSERT INTO " + table + " (id, payload) VALUES (:id, :payload)")
                            .bind("id", 2L).bind("payload", "rolled-back").fetch().rowsUpdated()
                            .doOnNext(count -> assertEquals(Long.valueOf(1), count))
                            .then(client.sql("SELECT payload FROM " + table + " WHERE id=2")
                                    .map((row, metadata) -> row.get(0, String.class)).one().single()
                                    .doOnNext(value -> assertEquals("rolled-back", value)))
                            .then(Mono.error(expected));
                    assertSame(expected, assertThrows(RollbackSignal.class,
                            () -> transaction.transactional(rollback).block(DATABASE_DEADLINE)));
                    assertEquals(Long.valueOf(0), count(client, table, 2));

                    // take(1) cancels an unfinished transaction only after its INSERT has executed.
                    assertEquals(Long.valueOf(1), transaction.execute(status -> client.sql("INSERT INTO " + table
                                            + " (id, payload) VALUES (3, 'cancelled')")
                                    .fetch().rowsUpdated().concatWith(Mono.<Long>never()))
                            .take(1).blockLast(DATABASE_DEADLINE));
                    // Reusing the primary key waits for rollback's lock release and fails if cancellation committed.
                    assertEquals(Long.valueOf(1), client.sql("INSERT INTO " + table
                                    + " (id, payload) VALUES (3, 'after-cancellation')")
                            .fetch().rowsUpdated().block(DATABASE_DEADLINE));
                    assertEquals("after-cancellation", client.sql("SELECT payload FROM " + table + " WHERE id=3")
                            .map((row, metadata) -> row.get(0, String.class)).one().block(DATABASE_DEADLINE));
                    assertEquals(Long.valueOf(1), count(client, table, 2147483648L));
                } finally {
                    client.sql("DROP TABLE IF EXISTS " + table).fetch().rowsUpdated().block(DATABASE_DEADLINE);
                }
            }
            // The mysql:// form uses the same owning configuration as the exercised jdbc:mysql:// form.
            try (AnnotationConfigApplicationContext plainUrlContext = context(uri)) {
                assertEquals("8.0.28", DatabaseClient.create(plainUrlContext.getBean(ConnectionFactory.class))
                        .sql("SELECT VERSION()").map((row, metadata) -> row.get(0, String.class))
                        .one().block(DATABASE_DEADLINE));
            }
            mysql.assertNoApplicationConnections();
        }
    }

    private static Long count(DatabaseClient client, String table, long id) {
        return client.sql("SELECT COUNT(*) FROM " + table + " WHERE id=:id").bind("id", id)
                .map((row, metadata) -> row.get(0, Long.class)).one().block(DATABASE_DEADLINE);
    }

    private static AnnotationConfigApplicationContext context(String uri) {
        R2DBCConfig config = new R2DBCConfig();
        ReflectionTestUtils.setField(config, "url", uri);
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(ConnectionFactory.class, config::connectionFactory);
        context.registerBean(ReactiveTransactionManager.class,
                () -> config.reactiveTransactionManager(context.getBean(ConnectionFactory.class)));
        try {
            context.refresh();
            return context;
        } catch (RuntimeException | Error failure) {
            try {
                context.close();
            } catch (Throwable cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private record StoredRow(Long id, String payload, BigDecimal amount, Boolean active,
                             LocalDateTime occurred, byte[] data, String optional) { }

    private static final class RollbackSignal extends RuntimeException {
        private RollbackSignal() {
            super("Synthetic beta transaction rollback");
        }
    }
}
