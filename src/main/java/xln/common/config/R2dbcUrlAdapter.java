package xln.common.config;

import io.asyncer.r2dbc.mysql.MySqlConnectionConfiguration;
import io.asyncer.r2dbc.mysql.constant.SslMode;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Keeps the legacy xln URL contract at the configuration boundary, without exposing driver types. */
final class R2dbcUrlAdapter {

    private R2dbcUrlAdapter() { }

    static MySqlConnectionConfiguration parse(String url) {
        try {
            URI uri = new URI(url).parseServerAuthority();
            while ("jdbc".equals(uri.getScheme())) {
                uri = new URI(uri.getSchemeSpecificPart());
            }
            if (!"mysql".equals(uri.getScheme())) {
                throw new IllegalArgumentException();
            }

            Map<String, String> options = legacyOptions(uri);
            return MySqlConnectionConfiguration.builder()
                    .host(options.getOrDefault("host", "127.0.0.1"))
                    .port(Integer.parseInt(options.getOrDefault("port", "3306")))
                    .user(options.getOrDefault("user", "root"))
                    .password(options.get("password"))
                    .database(options.get("database"))
                    .connectTimeout(Duration.ofSeconds(5))
                    .sslMode(sslMode(options.getOrDefault("sslmode", "disable")))
                    .sslCa(options.get("sslrootcert"))
                    .sslCert(options.get("sslcert"))
                    .sslKey(options.get("sslkey"))
                    .sessionVariables("collation_connection='utf8mb4_unicode_ci'")
                    .createDatabaseIfNotExist(false)
                    .build();
        } catch (URISyntaxException | RuntimeException invalidUrl) {
            // URI/number/driver errors can include credentials or decoded query values. Do not retain their causes.
            throw new IllegalArgumentException("Invalid xln.r2dbc-config.url");
        }
    }

    private static Map<String, String> legacyOptions(URI uri) {
        Map<String, String> options = new HashMap<>();
        String userInfo = uri.getUserInfo();
        if (userInfo != null) {
            String[] credentials = userInfo.split(":", -1);
            options.put("user", credentials[0]);
            if (credentials.length > 1) {
                options.put("password", credentials[1]);
            }
        }
        if (uri.getPort() > 0) {
            options.put("port", Integer.toString(uri.getPort()));
        }
        String path = uri.getPath();
        if (path != null) {
            String database = path.startsWith("/") ? path.substring(1) : path;
            if (!database.isEmpty()) {
                options.put("database", database);
            }
        }
        String host = uri.getHost();
        if (host != null) {
            if (host.startsWith("[")) {
                host = host.substring(1);
            }
            if (host.endsWith("]")) {
                host = host.substring(0, host.length() - 1);
            }
            options.put("host", host);
        }

        // Deliberately use the decoded query before splitting, as the former parser did.
        String query = uri.getQuery();
        if (query != null) {
            for (String keyValue : query.split("&", -1)) {
                String[] pair = keyValue.split("=", -1);
                if (pair.length == 2 && !isBlank(pair[0]) && !isBlank(pair[1])) {
                    options.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                            URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
                }
            }
        }
        // Only the explicitly consumed legacy keys reach the driver builder above.
        return options;
    }

    private static boolean isBlank(String value) {
        return value.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c));
    }

    private static SslMode sslMode(String mode) {
        return switch (mode) {
            case "disable" -> SslMode.DISABLED;
            case "prefer" -> SslMode.PREFERRED;
            case "require" -> SslMode.REQUIRED;
            case "verify-ca" -> SslMode.VERIFY_CA;
            case "verify-full" -> SslMode.VERIFY_IDENTITY;
            default -> throw new IllegalArgumentException();
        };
    }
}
