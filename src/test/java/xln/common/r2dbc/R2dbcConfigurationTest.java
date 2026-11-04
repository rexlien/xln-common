package xln.common.r2dbc;

import io.asyncer.r2dbc.mysql.MySqlConnectionFactory;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.config.R2DBCConfig;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Configuration/linkage only. Actual database transactions belong to the isolated DB suite. */
@Timeout(10)
public class R2dbcConfigurationTest {

    @Test
    public void createsNativeMysqlFactoryWithoutOpeningAnExternalConnection() {
        R2DBCConfig config = new R2DBCConfig();
        ReflectionTestUtils.setField(config, "url", "mysql://fixture-user:fixture-password@127.0.0.1:3306/compatibility");
        ConnectionFactory factory = config.connectionFactory();
        assertInstanceOf(MySqlConnectionFactory.class, factory);
        assertEquals("MySQL", factory.getMetadata().getName());
    }

    @Test
    public void sessionCollationIsPreservedAndDatabaseCreationIsDisabled() {
        R2DBCConfig config = new R2DBCConfig();
        ReflectionTestUtils.setField(config, "url", "mysql://localhost?sessionVariables=collation_connection=latin1_swedish_ci"
                + "&createDatabaseIfNotExist=true");
        Object settings = ReflectionTestUtils.getField(config.connectionFactory(), "configuration");
        assertNotNull(settings);
        assertEquals(List.of("collation_connection='utf8mb4_unicode_ci'"),
                ReflectionTestUtils.getField(settings, "sessionVariables"));
        assertEquals(false, ReflectionTestUtils.getField(settings, "createDatabaseIfNotExist"));
    }

    @Test
    public void transactionManagerUsesTheSuppliedFactory() {
        R2DBCConfig config = new R2DBCConfig();
        ConnectionFactory factory = org.mockito.Mockito.mock(ConnectionFactory.class);
        R2dbcTransactionManager manager = assertInstanceOf(R2dbcTransactionManager.class,
                config.reactiveTransactionManager(factory));
        assertSame(factory, manager.getConnectionFactory());
    }
}
