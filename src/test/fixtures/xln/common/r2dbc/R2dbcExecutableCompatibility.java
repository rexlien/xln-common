package xln.common.r2dbc;

import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.ReactiveTransactionManager;
import xln.common.config.R2DBCConfig;

import java.time.Duration;

/** Runs from a real Boot executable archive, with the native driver in a nested dependency JAR. */
@Slf4j
public final class R2dbcExecutableCompatibility {

    public static void main(String[] args) throws Exception {
        ClassLoader applicationLoader = R2dbcExecutableCompatibility.class.getClassLoader();
        require(applicationLoader.getClass().getName().equals("org.springframework.boot.loader.launch.LaunchedClassLoader"),
                "Fixture must execute through Boot's nested-JAR classloader");
        require(ConnectionFactories.supports(ConnectionFactoryOptions.parse("r2dbc:mysql://localhost/fixture")),
                "R2DBC provider must be discoverable inside the executable archive");
        R2DBCConfig config = new R2DBCConfig();
        var urlField = R2DBCConfig.class.getDeclaredField("url");
        urlField.setAccessible(true);
        String url = System.getenv("XLN_FIXTURE_MYSQL_URL");
        require(url != null, "Isolated database endpoint must be supplied");
        urlField.set(config, url);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ConnectionFactory.class, config::connectionFactory);
            context.registerBean(ReactiveTransactionManager.class,
                    () -> config.reactiveTransactionManager(context.getBean(ConnectionFactory.class)));
            context.refresh();
            ConnectionFactory factory = context.getBean(ConnectionFactory.class);
            require(factory.getClass().getClassLoader() == applicationLoader,
                    "Native driver must load from the executable application's nested dependencies");
            String value = DatabaseClient.create(factory).sql("SELECT 'executable-ready' AS value")
                    .map((row, metadata) -> {
                        require(R2DBCConfig.class.getClassLoader() == applicationLoader,
                                "Owning configuration must remain available in asynchronous callbacks");
                        return row.get("value", String.class);
                    }).one().block(Duration.ofSeconds(10));
            require("executable-ready".equals(value), "Executable application's MySQL query must complete");
        }
        log.info("XLN_R2DBC_EXECUTABLE_OK");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
