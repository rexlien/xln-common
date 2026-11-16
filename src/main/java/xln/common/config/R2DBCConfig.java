package xln.common.config;

import io.asyncer.r2dbc.mysql.MySqlConnectionFactory;
import io.r2dbc.spi.ConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.data.convert.ReadingConverter;
import org.springframework.data.convert.WritingConverter;
import org.springframework.data.r2dbc.config.AbstractR2dbcConfiguration;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.data.r2dbc.repository.config.EnableR2dbcRepositories;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.List;

@Configuration
@EnableR2dbcRepositories
@EnableTransactionManagement
public class R2DBCConfig extends AbstractR2dbcConfiguration {

    @Value("${xln.r2dbc-config.url:mysql://localhost:3306}")
    private String url;

    @Override
    @Bean
    public ConnectionFactory connectionFactory() {
        return MySqlConnectionFactory.from(R2dbcUrlAdapter.parse(url));
    }

    @Override
    protected List<Object> getCustomConverters() {
        return List.of(TimestampDateReader.INSTANCE, TimestampDateWriter.INSTANCE);
    }

    @ReadingConverter
    private enum TimestampDateReader implements Converter<ZonedDateTime, Date> {
        INSTANCE;

        @Override
        public Date convert(ZonedDateTime source) {
            // The MySQL driver supplies the configured connection zone for TIMESTAMP values.
            return Date.from(source.toInstant());
        }
    }

    @WritingConverter
    private enum TimestampDateWriter implements Converter<Date, LocalDateTime> {
        INSTANCE;

        @Override
        public LocalDateTime convert(Date source) {
            // Retain the historical Spring Data Date writer's system-zone interpretation.
            return LocalDateTime.ofInstant(source.toInstant(), ZoneId.systemDefault());
        }
    }

    @Bean
    public ReactiveTransactionManager reactiveTransactionManager(@Autowired ConnectionFactory connectionFactory) {
        return new R2dbcTransactionManager(connectionFactory);
    }
}
