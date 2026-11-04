package xln.common.mongo;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import xln.common.config.MongoConfig;
import xln.common.grpc.ProtobufService;
import xln.common.proto.api.Api;
import xln.common.proxy.EndPoint;
import xln.common.service.MongoService;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Timeout(15)
public class MongoServiceConfigurationTest {

    @Test
    public void syncKeepsUriDefaultsAndPublicAccessorsAndClosesClient() {
        MongoClient client = mock(MongoClient.class);
        MongoDatabase database = mock(MongoDatabase.class);
        when(client.getDatabase("compatibility")).thenReturn(database);
        when(database.getCodecRegistry()).thenReturn(MongoClientSettings.getDefaultCodecRegistry());
        AtomicReference<ConnectionString> observed = new AtomicReference<>();
        try (MockedStatic<MongoClients> clients = mockStatic(MongoClients.class)) {
            clients.when(() -> MongoClients.create(any(ConnectionString.class))).thenAnswer(call -> {
                observed.set(call.getArgument(0));
                return client;
            });
            try (AnnotationConfigApplicationContext context = context(true, false)) {
                MongoService service = context.getBean(MongoService.class);
                MongoTemplate template = service.getMongoTemplate("fixture");
                assertNotNull(template);
                assertSame(template, service.getTemplate("fixture", MongoTemplate.class));
                assertSame(template, service.getSpringTemplate(MongoTemplate.class));
                assertNull(service.getReactiveMongoTemplate("fixture"));
                assertNull(service.getMongoTemplate("absent"));
                MongoClientSettings settings = MongoClientSettings.builder().applyConnectionString(observed.get()).build();
                assertEquals(10000, settings.getSocketSettings().getConnectTimeout(TimeUnit.MILLISECONDS));
                assertEquals(0, settings.getConnectionPoolSettings().getMinSize());
                assertNull(settings.getClusterSettings().getRequiredReplicaSetName());
                verify(client, never()).close();
            }
            verify(client).close();
        }
    }

    @Test
    public void reactiveAppliesConfiguredSettingsAndProtobufConversionsAndClosesClient() {
        com.mongodb.reactivestreams.client.MongoClient client = mock(com.mongodb.reactivestreams.client.MongoClient.class);
        com.mongodb.reactivestreams.client.MongoDatabase database = mock(com.mongodb.reactivestreams.client.MongoDatabase.class);
        when(client.getDatabase("compatibility")).thenReturn(database);
        when(database.getCodecRegistry()).thenReturn(MongoClientSettings.getDefaultCodecRegistry());
        AtomicReference<ConnectionString> observed = new AtomicReference<>();
        try (MockedStatic<com.mongodb.reactivestreams.client.MongoClients> clients =
                     mockStatic(com.mongodb.reactivestreams.client.MongoClients.class)) {
            clients.when(() -> com.mongodb.reactivestreams.client.MongoClients.create(any(ConnectionString.class))).thenAnswer(call -> {
                observed.set(call.getArgument(0));
                return client;
            });
            try (AnnotationConfigApplicationContext context = context(false, true)) {
                MongoService service = context.getBean(MongoService.class);
                ReactiveMongoTemplate template = service.getReactiveMongoTemplate("fixture");
                assertNotNull(template);
                assertSame(template, service.getSpringTemplate(ReactiveMongoTemplate.class));
                assertNull(service.getMongoTemplate("fixture"));
                MongoClientSettings settings = MongoClientSettings.builder().applyConnectionString(observed.get()).build();
                assertEquals(1234, settings.getSocketSettings().getConnectTimeout(TimeUnit.MILLISECONDS));
                assertEquals(3, settings.getConnectionPoolSettings().getMinSize());
                assertEquals("fixture-replica", settings.getClusterSettings().getRequiredReplicaSetName());
                Api.HttpApi message = Api.HttpApi.getDefaultInstance();
                Document document = new Document();
                template.getConverter().write(message, document);
                assertEquals(message, template.getConverter().read(Api.HttpApi.class, document));
                verify(client, never()).close();
            }
            verify(client).close();
        }
    }

    @Test
    public void syncRejectsNegativeConnectionTimeoutBeforeCreatingClient() {
        assertSyncRejectsNegativeOption(-1, 3, "connectTimeout must be >= 0");
    }

    @Test
    public void syncRejectsNegativeMinimumPoolSizeBeforeCreatingClient() {
        assertSyncRejectsNegativeOption(1234, -1, "minConnectionsPerHost must be >= 0");
    }

    private void assertSyncRejectsNegativeOption(int timeout, int minimumPoolSize, String message) {
        MongoConfig.MongoServerConfig server = server(true, false);
        server.setConnectionTimeout(timeout);
        server.setMinHostConnection(minimumPoolSize);
        try (MockedStatic<MongoClients> clients = mockStatic(MongoClients.class)) {
            BeanCreationException failure = assertThrows(BeanCreationException.class, () -> context(server));
            IllegalArgumentException cause = assertInstanceOf(IllegalArgumentException.class, failure.getMostSpecificCause());
            assertEquals(message, cause.getMessage());
            clients.verifyNoInteractions();
        }
    }

    private AnnotationConfigApplicationContext context(boolean sync, boolean reactive) {
        return context(server(sync, reactive));
    }

    private MongoConfig.MongoServerConfig server(boolean sync, boolean reactive) {
        MongoConfig.MongoServerConfig server = new MongoConfig.MongoServerConfig();
        server.setEndPoint(new EndPoint("fixture", List.of("127.0.0.1:27017")));
        server.setUser("fixture-user");
        server.setPw("fixture-password");
        server.setDatabase("compatibility");
        server.setConnectionTimeout(1234);
        server.setMinHostConnection(3);
        server.setReplSetName("fixture-replica");
        server.setWriteConcern("majority");
        server.setWriteAckTimeout(500);
        server.setNonReactive(sync);
        server.setReactive(reactive);
        return server;
    }

    private AnnotationConfigApplicationContext context(MongoConfig.MongoServerConfig server) {
        MongoConfig config = new MongoConfig();
        config.setMongoConfigs(Map.of("fixture", server));
        config.setAutoConfigSpringTemplate("fixture");
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(MongoService.class, () -> new MongoService(config, new ProtobufService(List.of())));
        try {
            context.refresh();
            return context;
        } catch (RuntimeException failure) {
            context.close();
            throw failure;
        }
    }
}
