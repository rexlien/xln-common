package xln.common.mongo;

import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration;
import org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration;
import org.springframework.boot.health.contributor.ReactiveHealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.mongodb.autoconfigure.health.MongoReactiveHealthContributorAutoConfiguration;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import reactor.core.publisher.Mono;
import xln.common.config.MongoConfig;
import xln.common.service.MongoService;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
class MongoHealthConfigurationTest {
    private final ReactiveMongoTemplate template = mock(ReactiveMongoTemplate.class);
    private final MongoService service = mock(MongoService.class);

    private ReactiveWebApplicationContextRunner context() {
        when(service.getSpringTemplate(ReactiveMongoTemplate.class)).thenReturn(template);
        when(service.getSpringTemplate(MongoTemplate.class)).thenReturn(mock(MongoTemplate.class));
        return new ReactiveWebApplicationContextRunner()
                .withUserConfiguration(MongoConfig.class)
                .withInitializer(context -> context.getBeanFactory().registerSingleton("mongoService", service))
                .withConfiguration(AutoConfigurations.of(HealthEndpointAutoConfiguration.class,
                        HealthContributorRegistryAutoConfiguration.class,
                        MongoReactiveHealthContributorAutoConfiguration.class))
                .withPropertyValues("xln.mongo-config.autoConfigSpringTemplate=default",
                        "management.endpoint.health.group.xln.include=mongo",
                        "management.endpoint.health.validate-group-membership=true");
    }

    @Test
    void templateOnlyConfigurationPassesStrictHealthGroupValidationAndReportsUp() {
        when(template.executeCommand(new Document("ping", 1))).thenReturn(Mono.just(new Document("ok", 1.0)));
        context().run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(com.mongodb.reactivestreams.client.MongoClient.class).isEmpty());
            verify(template, never()).executeCommand(any(Document.class));
            var indicator = context.getBean("mongoHealthIndicator", ReactiveHealthIndicator.class);
            assertEquals(Status.UP, indicator.health().block(Duration.ofSeconds(2)).getStatus());
            verify(template).executeCommand(new Document("ping", 1));
        });
    }

    @Test
    void unavailableMongoReportsDownInsteadOfFailingTheHealthPublisher() {
        when(template.executeCommand(new Document("ping", 1))).thenReturn(Mono.error(new IllegalStateException("fixture unavailable")));
        context().run(context -> {
            assertNull(context.getStartupFailure());
            var indicator = context.getBean("mongoHealthIndicator", ReactiveHealthIndicator.class);
            assertEquals(Status.DOWN, indicator.health().block(Duration.ofSeconds(2)).getStatus());
        });
    }

    @Test
    void synchronousOnlyMongoRetainsHealthWithoutBlockingTheSubscriberThread() {
        var runner = context();
        var sync = mock(MongoTemplate.class);
        when(service.getSpringTemplate(ReactiveMongoTemplate.class)).thenReturn(null);
        when(service.getSpringTemplate(MongoTemplate.class)).thenReturn(sync);
        Thread subscriber = Thread.currentThread();
        when(sync.executeCommand(new Document("ping", 1))).thenAnswer(invocation -> {
            assertNotSame(subscriber, Thread.currentThread());
            return new Document("ok", 1.0);
        });
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            verify(sync, never()).executeCommand(any(Document.class));
            var indicator = context.getBean("mongoHealthIndicator", ReactiveHealthIndicator.class);
            assertEquals(Status.UP, indicator.health().block(Duration.ofSeconds(2)).getStatus());
            verify(sync).executeCommand(new Document("ping", 1));
        });
    }
}
