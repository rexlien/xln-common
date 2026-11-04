package xln.common.r2dbc;

import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.utility.DockerImageName;
import xln.common.config.R2DBCConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 150, unit = TimeUnit.SECONDS)
public class R2dbcTlsContainerTest {

    private static final Logger log = LoggerFactory.getLogger(R2dbcTlsContainerTest.class);
    private static final Duration QUERY_DEADLINE = Duration.ofSeconds(7);
    private static final Duration ASSERTION_DEADLINE = Duration.ofSeconds(10);
    private static Certificates certificates;
    private static MysqlFixture mysql;
    private static MysqlFixture disabledMysql;

    @BeforeAll
    static void startTlsMysql() throws Exception {
        try {
            certificates = Certificates.create();
            mysql = MysqlFixture.start("r2dbc_tls_" + namespace(), certificates,
                    certificates.serverCertificate(), certificates.serverKey(), true, true);
            disabledMysql = MysqlFixture.start("r2dbc_tls_disabled_" + namespace(), null,
                    null, null, false, false);
        } catch (Exception | Error failure) {
            AssertionError cleanupFailure = closeOwnedResources();
            if (cleanupFailure != null) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @AfterAll
    static void stopTlsMysql() {
        AssertionError cleanupFailure = closeOwnedResources();
        if (cleanupFailure != null) {
            throw cleanupFailure;
        }
    }

    @Test
    public void requireEncryptsSelectAgainstLocallyTrustedServer() {
        assertEncryptedSelect("require", null, "localhost");
    }

    @Test
    public void verifyCaEncryptsSelectWithLocalCa() {
        assertEncryptedSelect("verify-ca", certificates.caCertificate(), "localhost");
    }

    @Test
    public void verifyFullEncryptsSelectForCertificateSubjectAlternativeName() {
        assertEncryptedSelect("verify-full", certificates.caCertificate(), "localhost");
    }

    @Test
    public void verifyCaRejectsWrongTrustCa() {
        assertEncryptedSelect(mysql, "verify-ca", certificates.caCertificate(), "localhost");
        assertConnectionRejected(mysql, mysql.url("verify-ca", certificates.badCaCertificate(), "localhost"),
                "verify-ca must reject a server certificate signed by an untrusted CA", ExpectedTlsFailure.CERTIFICATE);
    }

    @Test
    public void verifyFullRejectsWrongHostname() throws Exception {
        try (MysqlFixture mismatch = MysqlFixture.start("r2dbc_tls_mismatch_" + namespace(), certificates,
                certificates.mismatchCertificate(), certificates.mismatchKey(), true, true)) {
            assertEncryptedSelect(mismatch, "verify-ca", certificates.caCertificate(), "127.0.0.1");
            assertConnectionRejected(mismatch, mismatch.url("verify-full", certificates.caCertificate(), "127.0.0.1"),
                    "verify-full must reject a certificate whose SAN does not contain the connection host",
                    ExpectedTlsFailure.HOSTNAME);
        }
    }

    @Test
    public void preferAllowsPlainConnectionWhenTlsIsDisabled() {
        assertPlainSelect(disabledMysql);
    }

    @Test
    public void requireRejectsPlainConnectionWhenTlsIsDisabled() {
        assertPlainSelect(disabledMysql);
        assertConnectionRejected(disabledMysql, disabledMysql.url("require", null, "localhost"),
                "sslmode=require must reject the TLS-disabled MySQL server", ExpectedTlsFailure.TLS_UNAVAILABLE);
    }

    @Test
    public void defaultDisabledSslRejectsColdCachingSha2Authentication() {
        disabledMysql.assertRootAuthenticatedReady();
        disabledMysql.flushAuthenticationCache();
        String uri = disabledMysql.urlWithDefaultSsl("localhost");
        try (AnnotationConfigApplicationContext context = contextFor(uri)) {
            DatabaseClient client = DatabaseClient.create(context.getBean(ConnectionFactory.class));
            AtomicReference<Throwable> observedFailure = new AtomicReference<>();
            assertTimeoutPreemptively(ASSERTION_DEADLINE, () -> {
                try {
                    client.sql("SELECT 'cold-auth-check'").fetch().first().block(QUERY_DEADLINE);
                } catch (Throwable failure) {
                    if (isTimeout(failure)) {
                        fail("The bounded cold authentication query timed out");
                    }
                    observedFailure.set(failure);
                }
            });
            assertNotNull(observedFailure.get(),
                    "A cold caching_sha2_password login must fail when SSL is disabled and RSA retrieval is not configured");
            assertTrue(hasExactException(observedFailure.get(), "io.r2dbc.spi.R2dbcPermissionDeniedException"),
                    "The cold login must expose the R2DBC permission-denied failure");
            assertTrue(hasMessage(observedFailure.get(), "authentication type")
                            && hasMessage(observedFailure.get(), "must require ssl"),
                    "The cold login failure must identify that caching_sha2_password requires SSL");
        }
    }

    private static void assertEncryptedSelect(String sslMode, Path trustCertificate, String host) {
        assertEncryptedSelect(mysql, sslMode, trustCertificate, host);
    }

    private static void assertEncryptedSelect(MysqlFixture fixture, String sslMode, Path trustCertificate, String host) {
        fixture.flushAuthenticationCache();
        String uri = fixture.url(sslMode, trustCertificate, host);
        try (AnnotationConfigApplicationContext context = contextFor(uri)) {
            DatabaseClient client = DatabaseClient.create(context.getBean(ConnectionFactory.class));
            String result = boundedQuery(sslMode, () -> client.sql("SELECT 'tls-ready' AS ready")
                    .map((row, metadata) -> row.get("ready", String.class)).one().block(QUERY_DEADLINE));
            assertEquals("tls-ready", result, "R2DBCConfig must execute the SELECT through its TLS connection");
            String negotiatedCipher = boundedQuery(sslMode, () -> client.sql("SHOW SESSION STATUS LIKE 'Ssl_cipher'")
                    .map((row, metadata) -> row.get(1, String.class)).one().block(QUERY_DEADLINE));
            assertNotNull(negotiatedCipher, "MySQL must expose the session TLS cipher status");
            assertFalse(negotiatedCipher.isBlank(), "The R2DBC session must use encrypted TLS");
        }
    }

    private static void assertPlainSelect(MysqlFixture fixture) {
        fixture.assertAuthenticatedReady();
        String uri = fixture.url("prefer", null, "localhost");
        try (AnnotationConfigApplicationContext context = contextFor(uri)) {
            DatabaseClient client = DatabaseClient.create(context.getBean(ConnectionFactory.class));
            String value = boundedQuery("prefer", () -> client.sql("SELECT 'plain-ready' AS ready")
                    .map((row, metadata) -> row.get("ready", String.class)).one().block(QUERY_DEADLINE));
            assertEquals("plain-ready", value, "The TLS-disabled fixture must accept the preferred plaintext mode");
            String cipher = boundedQuery("prefer", () -> client.sql("SHOW SESSION STATUS LIKE 'Ssl_cipher'")
                    .map((row, metadata) -> row.get(1, String.class)).one().block(QUERY_DEADLINE));
            assertNotNull(cipher, "MySQL must expose the session TLS cipher status");
            assertTrue(cipher.isEmpty(), "sslmode=prefer must permit a plaintext session when TLS is disabled");
        }
    }

    private static void assertConnectionRejected(MysqlFixture fixture, String uri, String failureMessage,
                                                ExpectedTlsFailure expectedFailure) {
        fixture.flushAuthenticationCache();
        try (AnnotationConfigApplicationContext context = contextFor(uri)) {
            DatabaseClient client = DatabaseClient.create(context.getBean(ConnectionFactory.class));
            AtomicBoolean rejected = new AtomicBoolean();
            assertTimeoutPreemptively(ASSERTION_DEADLINE, () -> {
                try {
                    client.sql("SELECT 'tls-rejection-check'").fetch().first().block(QUERY_DEADLINE);
                } catch (Throwable failure) {
                    if (isTimeout(failure)) {
                        fail("The bounded TLS rejection query timed out");
                    }
                    if (!hasExpectedTlsFailure(failure, expectedFailure)) {
                        throw new AssertionError(failureMessage + " (unexpected failure type "
                                + failure.getClass().getSimpleName() + ")");
                    }
                    rejected.set(true);
                }
            });
            assertTrue(rejected.get(), failureMessage);
        }
    }

    private static boolean hasExpectedTlsFailure(Throwable failure, ExpectedTlsFailure expectedFailure) {
        switch (expectedFailure) {
            case CERTIFICATE:
                return hasExceptionSimpleName(failure, "SSLHandshakeException", "CertificateException",
                        "CertPathValidatorException", "SunCertPathBuilderException")
                        && (hasMessage(failure, "pkix path building failed")
                        || hasMessage(failure, "unable to find valid certification path")
                        || hasMessage(failure, "trustanchors")
                        || hasMessage(failure, "unknown_ca")
                        || hasMessage(failure, "certificate_unknown")
                        || hasMessage(failure, "unable to get local issuer certificate"));
            case HOSTNAME:
                return hasExactException(failure, "javax.net.ssl.SSLException")
                        && hasMessage(failure, "hostname") && hasMessage(failure, "could not be verified");
            case TLS_UNAVAILABLE:
                return hasExactException(failure, "io.r2dbc.spi.R2dbcPermissionDeniedException")
                        && hasMessage(failure, "server does not support ssl")
                        && hasMessage(failure, "mode 'required' requires ssl");
        }
        return false;
    }

    private static boolean hasExactException(Throwable failure, String className) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current.getClass().getName().equals(className)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasExceptionSimpleName(Throwable failure, String... simpleNames) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            for (String simpleName : simpleNames) {
                if (current.getClass().getSimpleName().equals(simpleName)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasMessage(Throwable failure, String text) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains(text)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTimeout(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("timeout")) {
                return true;
            }
        }
        return false;
    }

    private static AnnotationConfigApplicationContext contextFor(String uri) {
        R2DBCConfig config = new R2DBCConfig();
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                "xln.r2dbc-config.url=" + uri);
        context.registerBean(ConnectionFactory.class, () -> {
            context.getAutowireCapableBeanFactory().autowireBean(config);
            return config.connectionFactory();
        });
        try {
            context.refresh();
            return context;
        } catch (Throwable failure) {
            try {
                context.close();
            } catch (Throwable closeFailure) {
                throw new AssertionError("R2DBC TLS test context cleanup failed ("
                        + closeFailure.getClass().getSimpleName() + ")");
            }
            throw new AssertionError("R2DBCConfig failed to construct the TLS test factory ("
                    + failure.getClass().getSimpleName() + ")");
        }
    }

    private static <T> T boundedQuery(String sslMode, ThrowingSupplier<T> operation) {
        try {
            return assertTimeoutPreemptively(ASSERTION_DEADLINE, operation);
        } catch (Throwable failure) {
            throw new AssertionError("R2DBC TLS query failed or exceeded its bound for sslmode=" + sslMode
                    + " (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private static AssertionError closeOwnedResources() {
        StringBuilder failures = new StringBuilder();
        MysqlFixture[] fixtures = {disabledMysql, mysql};
        for (MysqlFixture fixture : fixtures) {
            if (fixture != null) {
                try {
                    fixture.close();
                } catch (Throwable failure) {
                    appendCleanupFailure(failures, failure);
                }
            }
        }
        disabledMysql = null;
        mysql = null;
        if (certificates != null) {
            try {
                certificates.close();
            } catch (Throwable failure) {
                appendCleanupFailure(failures, failure);
            }
            certificates = null;
        }
        return failures.isEmpty() ? null : new AssertionError("R2DBC TLS fixture cleanup failed: " + failures);
    }

    private static void appendCleanupFailure(StringBuilder failures, Throwable failure) {
        if (!failures.isEmpty()) {
            failures.append(", ");
        }
        failures.append(failure.getClass().getSimpleName());
    }

    private enum ExpectedTlsFailure {
        CERTIFICATE,
        HOSTNAME,
        TLS_UNAVAILABLE
    }

    private static String namespace() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static final class MysqlFixture implements AutoCloseable {
        private static final String IMAGE = "mysql:8.4.7";
        private static final String CERT_DIRECTORY = "/etc/mysql";
        private final GenericContainer<?> container;
        private final String database;
        private final String user;
        private final String password;

        private MysqlFixture(GenericContainer<?> container, String database, String user, String password) {
            this.container = container;
            this.database = database;
            this.user = user;
            this.password = password;
        }

        static MysqlFixture start(String database, Certificates certificates, Path serverCertificate,
                                  Path serverKey, boolean tls, boolean requireSecureTransport) throws Exception {
            String user = "r2dbc_fixture";
            String password = "synthetic_" + namespace();
            GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(IMAGE))
                    .withExposedPorts(3306)
                    .withEnv("MYSQL_ROOT_PASSWORD", "synthetic_root_fixture_password")
                    .withEnv("MYSQL_DATABASE", database)
                    .withEnv("MYSQL_USER", user)
                    .withEnv("MYSQL_PASSWORD", password)
                    .withLogConsumer(new Slf4jLogConsumer(log).withPrefix("mysql-tls-" + database))
                    .withReuse(false);
            if (tls) {
                Path caPath = Path.of(CERT_DIRECTORY, "r2dbc-ca.pem");
                Path certificatePath = Path.of(CERT_DIRECTORY, "r2dbc-server-cert.pem");
                Path keyPath = Path.of(CERT_DIRECTORY, "r2dbc-server-key.pem");
                container.withCopyFileToContainer(
                                org.testcontainers.utility.MountableFile.forHostPath(certificates.caCertificate()),
                                caPath.toString())
                        .withCopyFileToContainer(
                                org.testcontainers.utility.MountableFile.forHostPath(serverCertificate),
                                certificatePath.toString())
                        // The synthetic key lives in a host-only 0700 directory; mode 0644 lets mysqld's mysql user read the copied file.
                        .withCopyFileToContainer(
                                org.testcontainers.utility.MountableFile.forHostPath(serverKey), keyPath.toString())
                        .withCommand("--ssl-ca=" + caPath, "--ssl-cert=" + certificatePath,
                                "--ssl-key=" + keyPath, "--require_secure_transport=" + (requireSecureTransport ? "ON" : "OFF"));
            } else {
                container.withCommand("--tls-version=");
            }
            container.waitingFor(new WaitAllStrategy()
                    .withStrategy(Wait.forLogMessage(".*MySQL init process done\\. Ready for start up\\..*\\n", 1))
                    .withStrategy(Wait.forListeningPort())
                    .withStrategy(Wait.forSuccessfulCommand(authenticatedReadinessCommand())))
                    .withStartupTimeout(Duration.ofSeconds(60));
            try {
                container.start();
                MysqlFixture fixture = new MysqlFixture(container, database, user, password);
                fixture.assertAuthenticatedReady();
                return fixture;
            } catch (Exception | Error failure) {
                try {
                    container.stop();
                } catch (Throwable cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        String url(String sslMode, Path trustCertificate, String host) {
            String uri = R2dbcTransactionContainerTest.mysqlUri(user, password, host,
                    container.getMappedPort(3306), database) + "?sslmode=" + sslMode;
            if (trustCertificate != null) {
                uri += "&sslrootcert=" + trustCertificate;
            }
            return uri;
        }

        String urlWithDefaultSsl(String host) {
            return R2dbcTransactionContainerTest.mysqlUri(user, password, host,
                    container.getMappedPort(3306), database);
        }

        private static String authenticatedReadinessCommand() {
            // Only the synthetic readiness client may retrieve a key; native cold-auth tests flush this cache again.
            return "MYSQL_PWD=\"$MYSQL_PASSWORD\" mysql --get-server-public-key --connect-timeout=2 --protocol=TCP "
                    + "-h127.0.0.1 -u\"$MYSQL_USER\" \"$MYSQL_DATABASE\" --batch --skip-column-names -e 'SELECT 1'";
        }

        void assertAuthenticatedReady() {
            try {
                var result = assertTimeoutPreemptively(Duration.ofSeconds(10),
                        () -> container.execInContainer("sh", "-c", authenticatedReadinessCommand()));
                assertEquals(0, result.getExitCode(),
                        "The isolated TLS fixture must accept an authenticated TCP query: " + result.getStderr());
                assertEquals("1", result.getStdout().trim());
                log.info("MySQL authenticated TCP readiness: database={}, exitCode={}, result={}",
                        database, result.getExitCode(), result.getStdout().trim());
            } catch (Exception failure) {
                throw new AssertionError("The isolated MySQL user readiness check failed ("
                        + failure.getClass().getSimpleName() + ")");
            }
        }

        void assertRootAuthenticatedReady() {
            String command = "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql --connect-timeout=2 --protocol=SOCKET "
                    + "-uroot \"$MYSQL_DATABASE\" --batch --skip-column-names -e 'SELECT 1'";
            try {
                var result = assertTimeoutPreemptively(Duration.ofSeconds(10),
                        () -> container.execInContainer("sh", "-c", command));
                assertEquals(0, result.getExitCode(), "Root must establish authenticated readiness before flushing auth state");
                assertEquals("1", result.getStdout().trim());
            } catch (Exception failure) {
                throw new AssertionError("The independent MySQL root readiness check failed ("
                        + failure.getClass().getSimpleName() + ")");
            }
        }

        void flushAuthenticationCache() {
            String command = "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql --connect-timeout=2 --protocol=SOCKET "
                    + "-uroot \"$MYSQL_DATABASE\" --batch --skip-column-names -e 'FLUSH PRIVILEGES'";
            try {
                var result = assertTimeoutPreemptively(Duration.ofSeconds(10),
                        () -> container.execInContainer("sh", "-c", command));
                assertEquals(0, result.getExitCode(), "Root must flush the fixture server's authentication cache");
            } catch (Exception failure) {
                throw new AssertionError("Unable to prepare a cold R2DBC authentication check ("
                        + failure.getClass().getSimpleName() + ")");
            }
        }

        @Override
        public void close() {
            container.stop();
            assertFalse(container.isRunning(), "The manually owned TLS MySQL container must be stopped");
        }
    }

    static final class Certificates implements AutoCloseable {
        private static final Duration OPENSSL_DEADLINE = Duration.ofSeconds(15);
        private final Path directory;
        private final Path caCertificate;
        private final Path badCaCertificate;
        private final Path serverCertificate;
        private final Path serverKey;
        private final Path mismatchCertificate;
        private final Path mismatchKey;

        private Certificates(Path directory, Path caCertificate, Path badCaCertificate, Path serverCertificate,
                             Path serverKey, Path mismatchCertificate, Path mismatchKey) {
            this.directory = directory;
            this.caCertificate = caCertificate;
            this.badCaCertificate = badCaCertificate;
            this.serverCertificate = serverCertificate;
            this.serverKey = serverKey;
            this.mismatchCertificate = mismatchCertificate;
            this.mismatchKey = mismatchKey;
        }

        static Certificates create() throws Exception {
            Path directory = Files.createTempDirectory("r2dbc-tls-fixture-");
            Path caKey = directory.resolve("ca-key.pem");
            Path caCertificate = directory.resolve("ca.pem");
            Path badCaKey = directory.resolve("bad-ca-key.pem");
            Path badCaCertificate = directory.resolve("bad-ca.pem");
            Path serverKey = directory.resolve("server-key.pem");
            Path serverRequest = directory.resolve("server.csr");
            Path serverCertificate = directory.resolve("server-cert.pem");
            Path mismatchKey = directory.resolve("mismatch-key.pem");
            Path mismatchRequest = directory.resolve("mismatch.csr");
            Path mismatchCertificate = directory.resolve("mismatch-cert.pem");
            Path serverExtensions = directory.resolve("server-extensions.cnf");
            Path mismatchExtensions = directory.resolve("mismatch-extensions.cnf");
            try {
                Files.setPosixFilePermissions(directory, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
                Files.writeString(serverExtensions, "basicConstraints=critical,CA:FALSE\n"
                        + "keyUsage=critical,digitalSignature,keyEncipherment\n"
                        + "extendedKeyUsage=serverAuth\n"
                        + "subjectAltName=DNS:localhost,IP:127.0.0.1\n");
                Files.writeString(mismatchExtensions, "basicConstraints=critical,CA:FALSE\n"
                        + "keyUsage=critical,digitalSignature,keyEncipherment\n"
                        + "extendedKeyUsage=serverAuth\n"
                        + "subjectAltName=DNS:mismatch.invalid\n");

                runOpenSsl(directory, "generate local CA private key", "genpkey", "-algorithm", "RSA",
                        "-pkeyopt", "rsa_keygen_bits:2048", "-out", caKey.toString());
                runOpenSsl(directory, "create local CA certificate", "req", "-x509", "-new", "-key", caKey.toString(),
                        "-sha256", "-days", "1", "-subj", "/CN=R2dbcNativeTestCA", "-out", caCertificate.toString(),
                        "-addext", "basicConstraints=critical,CA:TRUE", "-addext",
                        "keyUsage=critical,keyCertSign,cRLSign");

                runOpenSsl(directory, "generate unrelated CA private key", "genpkey", "-algorithm", "RSA",
                        "-pkeyopt", "rsa_keygen_bits:2048", "-out", badCaKey.toString());
                runOpenSsl(directory, "create unrelated CA certificate", "req", "-x509", "-new", "-key", badCaKey.toString(),
                        "-sha256", "-days", "1", "-subj", "/CN=R2dbcUntrustedTestCA", "-out", badCaCertificate.toString(),
                        "-addext", "basicConstraints=critical,CA:TRUE", "-addext",
                        "keyUsage=critical,keyCertSign,cRLSign");

                runOpenSsl(directory, "generate TLS server private key", "genpkey", "-algorithm", "RSA",
                        "-pkeyopt", "rsa_keygen_bits:2048", "-out", serverKey.toString());
                runOpenSsl(directory, "create TLS server certificate request", "req", "-new", "-key", serverKey.toString(),
                        "-subj", "/CN=localhost", "-out", serverRequest.toString());
                runOpenSsl(directory, "sign TLS server certificate", "x509", "-req", "-in", serverRequest.toString(),
                        "-CA", caCertificate.toString(), "-CAkey", caKey.toString(), "-CAcreateserial", "-out",
                        serverCertificate.toString(), "-days", "1", "-sha256", "-extfile", serverExtensions.toString());

                runOpenSsl(directory, "generate mismatch server private key", "genpkey", "-algorithm", "RSA",
                        "-pkeyopt", "rsa_keygen_bits:2048", "-out", mismatchKey.toString());
                runOpenSsl(directory, "create mismatch server certificate request", "req", "-new", "-key", mismatchKey.toString(),
                        "-subj", "/CN=mismatch.invalid", "-out", mismatchRequest.toString());
                runOpenSsl(directory, "sign hostname-mismatch server certificate", "x509", "-req", "-in",
                        mismatchRequest.toString(), "-CA", caCertificate.toString(), "-CAkey", caKey.toString(),
                        "-CAcreateserial", "-out", mismatchCertificate.toString(), "-days", "1", "-sha256",
                        "-extfile", mismatchExtensions.toString());

                // Docker copies files with their mode as root; these modes let mysqld's mysql user read the synthetic TLS material.
                Files.setPosixFilePermissions(caCertificate, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ,
                        PosixFilePermission.OTHERS_READ));
                Files.setPosixFilePermissions(serverCertificate, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ,
                        PosixFilePermission.OTHERS_READ));
                Files.setPosixFilePermissions(serverKey, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ,
                        PosixFilePermission.OTHERS_READ));
                Files.setPosixFilePermissions(mismatchKey, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ,
                        PosixFilePermission.OTHERS_READ));
                return new Certificates(directory, caCertificate, badCaCertificate, serverCertificate, serverKey,
                        mismatchCertificate, mismatchKey);
            } catch (Exception | Error failure) {
                deleteTree(directory);
                throw failure;
            }
        }

        private static void runOpenSsl(Path directory, String operation, String... arguments) throws Exception {
            Path diagnostics = Files.createTempFile(directory, "openssl-", ".log");
            Process process = null;
            try {
                String[] command = new String[arguments.length + 1];
                command[0] = "openssl";
                System.arraycopy(arguments, 0, command, 1, arguments.length);
                process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(diagnostics.toFile()).start();
                if (!process.waitFor(OPENSSL_DEADLINE.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroy();
                    if (!process.waitFor(1, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        process.waitFor(1, TimeUnit.SECONDS);
                    }
                    throw new AssertionError("OpenSSL " + operation + " exceeded its bounded deadline");
                }
                if (process.exitValue() != 0) {
                    throw new AssertionError("OpenSSL " + operation + " failed with exit code " + process.exitValue());
                }
            } finally {
                if (process != null && process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(1, TimeUnit.SECONDS);
                }
                Files.deleteIfExists(diagnostics);
            }
        }

        Path caCertificate() {
            return caCertificate;
        }

        Path badCaCertificate() {
            return badCaCertificate;
        }

        Path serverCertificate() {
            return serverCertificate;
        }

        Path serverKey() {
            return serverKey;
        }

        Path mismatchCertificate() {
            return mismatchCertificate;
        }

        Path mismatchKey() {
            return mismatchKey;
        }

        @Override
        public void close() {
            deleteTree(directory);
        }

        private static void deleteTree(Path root) {
            if (root == null || Files.notExists(root)) {
                return;
            }
            try (var paths = Files.walk(root)) {
                paths.sorted((left, right) -> right.getNameCount() - left.getNameCount()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException failure) {
                        throw new IllegalStateException("Unable to remove a temporary R2DBC TLS fixture file");
                    }
                });
            } catch (IOException failure) {
                throw new IllegalStateException("Unable to remove temporary R2DBC TLS fixture files");
            }
        }
    }
}
