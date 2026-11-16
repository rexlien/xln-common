package xln.common.r2dbc;

import io.asyncer.r2dbc.mysql.MySqlConnectionFactory;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.data.r2dbc.convert.MappingR2dbcConverter;
import org.springframework.data.r2dbc.mapping.OutboundRow;
import org.springframework.data.relational.core.mapping.RelationalMappingContext;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.config.R2DBCConfig;

import java.util.List;
import java.util.Date;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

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

    @Test
    public void timestampDatesKeepDriverZoneAndLegacyDateWrites() {
        R2DBCConfig config = new R2DBCConfig();
        ReflectionTestUtils.setField(config, "url", "mysql://localhost/compatibility");
        StaticApplicationContext context = new StaticApplicationContext();
        context.getBeanFactory().registerSingleton("connectionFactory", config.connectionFactory());
        config.setApplicationContext(context);
        var conversions = config.r2dbcCustomConversions();
        DefaultConversionService service = new DefaultConversionService();
        conversions.registerConvertersIn(service);
        assertTrue(conversions.hasCustomReadTarget(ZonedDateTime.class, Date.class));
        LocalDateTime wallTime = LocalDateTime.parse("2020-01-02T03:04:05");
        List<String> zones = List.of("UTC", "Asia/Tokyo", "America/Los_Angeles");
        List<String> instants = List.of("2020-01-02T03:04:05Z", "2020-01-01T18:04:05Z", "2020-01-02T11:04:05Z");
        for (int index = 0; index < zones.size(); index++) {
            Date value = service.convert(wallTime.atZone(ZoneId.of(zones.get(index))), Date.class);
            assertEquals(Date.from(Instant.parse(instants.get(index))), value);
        }
        Date original = Date.from(Instant.parse("2020-01-02T03:04:05Z"));
        assertEquals(LocalDateTime.ofInstant(original.toInstant(), ZoneId.systemDefault()),
                service.convert(original, LocalDateTime.class), "Existing Date write conversion stays unchanged");
        RelationalMappingContext mapping = new RelationalMappingContext();
        mapping.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        mapping.afterPropertiesSet();
        MappingR2dbcConverter converter = new MappingR2dbcConverter(mapping, conversions);
        OutboundRow outbound = new OutboundRow();
        converter.write(new TimestampRow(original), outbound);
        assertEquals(1, outbound.size());
        assertEquals(LocalDateTime.ofInstant(original.toInstant(), ZoneId.systemDefault()),
                outbound.values().iterator().next().getValue(),
                "Repository writes must bind a driver-supported local timestamp, not Date");
    }

    private record TimestampRow(Date timestamp) { }
}
