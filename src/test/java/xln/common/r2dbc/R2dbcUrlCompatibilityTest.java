package xln.common.r2dbc;

import io.asyncer.r2dbc.mysql.MySqlConnectionConfiguration;
import io.asyncer.r2dbc.mysql.MySqlSslConfiguration;
import io.asyncer.r2dbc.mysql.collation.CharCollation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.config.R2DBCConfig;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/** Characterizes the URL contract owned by R2DBCConfig, without connecting to a database. */
@Timeout(10)
public class R2dbcUrlCompatibilityTest {

    @Test
    public void missingPartsUseLegacyDefaults() {
        Settings settings = parse("mysql:/");
        assertConnection(settings, "root", null, "127.0.0.1", 3306, null);
        assertEquals(Duration.ofSeconds(5), settings.connectTimeout());
        assertEquals("disable", settings.sslMode());
        assertEquals(StandardCharsets.UTF_8, settings.charset());
        assertNull(settings.queryTimeout());
        assertNull(settings.rootCert());
        assertNull(settings.clientCert());
        assertNull(settings.clientKey());
    }

    @Test
    public void explicitLocalhostAndAuthorityValuesAreRetained() {
        assertConnection(parse("mysql://fixture-user:fixture-password@localhost:3307/fixture-db"),
                "fixture-user", "fixture-password", "localhost", 3307, "fixture-db");
    }

    @Test
    public void nonblankQueryOptionsOverrideAuthorityAndPath() {
        assertConnection(parse("mysql://authority-user:authority-password@localhost:3307/authority-db"
                        + "?user=query-user&password=query-password&host=127.0.0.2&port=3308&database=query-db"),
                "query-user", "query-password", "127.0.0.2", 3308, "query-db");
    }

    @Test
    public void lastRepeatedValueWinsAndBlankQueryValuesAreIgnored() {
        assertConnection(parse("mysql://authority-user:authority-password@localhost/authority-db"
                        + "?user=first&user=last&user=&password=%20&database=&host=&port=&=ignored"),
                "last", "authority-password", "localhost", 3306, "authority-db");
    }

    @Test
    public void suppliedEmptyAuthorityPasswordIsRetained() {
        assertConnection(parse("mysql://fixture-user:@localhost/fixture-db"),
                "fixture-user", "", "localhost", 3306, "fixture-db");
    }

    @Test
    public void authorityAndPathArePercentDecodedBeforeCredentialSplitting() {
        assertConnection(parse("mysql://alpha%3Abeta:gamma%3Adelta@localhost/schema%2Fpart"),
                "alpha", "beta", "localhost", 3306, "schema/part");
    }

    @Test
    public void queryDecodingRetainsLegacyReservedDelimiterAndPlusBehavior() {
        assertConnection(parse("mysql://authority-user:authority-password@localhost/authority-db"
                        + "?password=a%26b&user=ignored%3Dvalue&database=one%252Ftwo"),
                "authority-user", "a", "localhost", 3306, "one/two");
        assertEquals("first last", parse("mysql://localhost?user=first+last").user());
        assertEquals("first+last", parse("mysql://localhost?user=first%252Blast").user());
        assertEquals(" ", parse("mysql://localhost?user=%2520").user());
    }

    @Test
    public void ipv6BracketsAreRemovedAndAuthorityPortZeroUsesDefault() {
        assertConnection(parse("mysql://fixture-user:fixture-password@[::1]:0/fixture-db"),
                "fixture-user", "fixture-password", "::1", 3306, "fixture-db");
        assertEquals(0, parse("mysql://localhost?port=0").port());
    }

    @Test
    public void lowercaseMysqlAndRecursiveJdbcPrefixesAreAccepted() {
        assertConnection(parse("jdbc:jdbc:mysql://fixture-user:fixture-password@localhost:3307/fixture-db"),
                "fixture-user", "fixture-password", "localhost", 3307, "fixture-db");
    }

    @Test
    public void unsupportedAndUppercaseSchemesFailWithoutEchoingCredentials() {
        assertSanitizedFailure("postgres://fixture-user:fixture-password@localhost/fixture-db");
        assertSanitizedFailure("MYSQL://fixture-user:fixture-password@localhost/fixture-db");
    }

    @Test
    public void unrelatedDriverQueryKeysRemainIgnored() {
        Settings settings = parse("mysql://localhost?charset=LATIN1&connectTimeout=1&connectionTimeout=1"
                + "&queryTimeout=1&statementTimeout=1&socketPath=/fixture/mysql.sock&unixSocket=/fixture/mysql.sock"
                + "&applicationName=fixture&currentSchema=fixture&createDatabaseIfNotExist=true"
                + "&sessionVariables=collation_connection=latin1_swedish_ci&pool=true&sslMode=REQUIRED");
        assertConnection(settings, "root", null, "localhost", 3306, null);
        assertEquals(Duration.ofSeconds(5), settings.connectTimeout());
        assertNull(settings.queryTimeout());
        assertEquals(StandardCharsets.UTF_8, settings.charset());
        assertEquals("disable", settings.sslMode());
    }

    @Test
    public void disableSslModeIsRetained() {
        assertEquals("disable", parse("mysql://localhost?sslmode=disable").sslMode());
    }

    @Test
    public void preferSslModeIsRetained() {
        assertEquals("prefer", parse("mysql://localhost?sslmode=prefer").sslMode());
    }

    @Test
    public void requireSslModeIsRetained() {
        assertEquals("require", parse("mysql://localhost?sslmode=require").sslMode());
    }

    @Test
    public void verifyCaSslModeIsRetained() {
        assertEquals("verify-ca", parse("mysql://localhost?sslmode=verify-ca").sslMode());
    }

    @Test
    public void verifyFullSslModeIsRetained() {
        assertEquals("verify-full", parse("mysql://localhost?sslmode=verify-full").sslMode());
    }

    @Test
    public void pemFilePathsAreRetainedWithoutReadingFiles() {
        Settings settings = parse("mysql://localhost?sslmode=verify-full&sslrootcert=/fixture/ca.pem"
                + "&sslcert=/fixture/client.pem&sslkey=/fixture/client-key.pem");
        assertEquals("/fixture/ca.pem", settings.rootCert());
        assertEquals("/fixture/client.pem", settings.clientCert());
        assertEquals("/fixture/client-key.pem", settings.clientKey());
    }

    @Test
    public void invalidSslModesFailWithoutEchoingCredentials() {
        assertSanitizedFailure("mysql://fixture-user:fixture-password@localhost?sslmode=DISABLE");
        assertSanitizedFailure("mysql://fixture-user:fixture-password@localhost?sslmode=unknown");
    }

    @Test
    public void malformedUrlsFailWithoutEchoingCredentials() {
        assertSanitizedFailure("mysql://fixture-user:fixture-password@invalid host/fixture-db");
        assertSanitizedFailure("mysql://fixture-user:fixture-password@localhost/fixture%GG");
        assertSanitizedFailure("mysql://fixture-user:fixture-password@localhost?port=not-a-port");
        assertSanitizedFailure("mysql://fixture-user:fixture-password@localhost?port=65536");
    }

    @Test
    public void clientCertificateAndKeyMustBeConfiguredTogether() {
        assertSanitizedFailure("mysql://fixture-user:fixture-password@localhost?sslmode=require&sslcert=/fixture/client.pem");
        assertSanitizedFailure("mysql://fixture-user:fixture-password@localhost?sslmode=require&sslkey=/fixture/client-key.pem");
        assertSanitizedFailure("mysql://fixture-user:fixture-password@localhost?sslmode=disable&sslcert=/fixture/client.pem");
    }

    private static void assertConnection(Settings settings, String user, String password, String host,
                                         int port, String database) {
        assertAll(
                () -> assertEquals(user, settings.user()),
                () -> assertEquals(password, settings.password()),
                () -> assertEquals(host, settings.host()),
                () -> assertEquals(port, settings.port()),
                () -> assertEquals(database, settings.database()));
    }

    private static void assertSanitizedFailure(String url) {
        RuntimeException failure = assertThrows(RuntimeException.class, () -> parse(url));
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertFalse(String.valueOf(cause.getMessage()).contains("fixture-user"));
            assertFalse(String.valueOf(cause.getMessage()).contains("fixture-password"));
        }
    }

    private static Settings parse(String url) {
        R2DBCConfig owningConfig = new R2DBCConfig();
        ReflectionTestUtils.setField(owningConfig, "url", url);
        MySqlConnectionConfiguration config = (MySqlConnectionConfiguration)
                ReflectionTestUtils.getField(owningConfig.connectionFactory(), "configuration");
        assertNotNull(config);
        CharSequence password = (CharSequence) ReflectionTestUtils.getField(config, "password");
        String database = (String) ReflectionTestUtils.getField(config, "database");
        MySqlSslConfiguration ssl = (MySqlSslConfiguration) ReflectionTestUtils.getField(config, "ssl");
        assertNotNull(ssl);
        String sslMode = switch (ssl.getSslMode()) {
            case DISABLED -> "disable";
            case PREFERRED -> "prefer";
            case REQUIRED -> "require";
            case VERIFY_CA -> "verify-ca";
            case VERIFY_IDENTITY -> "verify-full";
            default -> throw new AssertionError("Unexpected SSL mode");
        };
        return new Settings((String) ReflectionTestUtils.getField(config, "user"),
                password == null ? null : password.toString(),
                (String) ReflectionTestUtils.getField(config, "domain"),
                (int) ReflectionTestUtils.getField(config, "port"),
                database == null || database.isEmpty() ? null : database,
                (Duration) ReflectionTestUtils.getField(config, "connectTimeout"),
                (Duration) ReflectionTestUtils.getField(config, "statementTimeout"),
                CharCollation.clientCharCollation().getCharset(), sslMode,
                ssl.getSslCa(), ssl.getSslCert(), ssl.getSslKey());
    }

    private record Settings(String user, String password, String host, int port, String database,
                            Duration connectTimeout, Duration queryTimeout, Charset charset, String sslMode,
                            String rootCert, String clientCert, String clientKey) { }
}
