package xln.common.mongo;

import com.google.protobuf.Any;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.ClientSessionException;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.utility.DockerImageName;
import xln.common.config.MongoConfig;
import xln.common.grpc.DefaultProtobufConfig;
import xln.common.grpc.ProtobufService;
import xln.common.proto.api.Api;
import xln.common.proxy.EndPoint;
import xln.common.service.MongoService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Exact beta baseline; passing operations do not establish Spring Data support or server lifecycle support. */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class MongoBetaVersionContainerTest {

    // Docker Hub metadata checked 2026-11-03: this index includes Linux amd64, arm64/v8 and s390x.
    private static final String IMAGE = "mongo:4.2.1@sha256:6ca49afbcb2b44aedf53f5f27b20c99813f500981b6d62193aa770e8340461cb";
    private static final Duration DATABASE_DEADLINE = Duration.ofSeconds(10);
    private static final String USER = "mongo_fixture";
    private static final String PASSWORD = "synthetic_mongo_fixture_password";

    @Test
    public void mongo421ReadsHistoricalProtobufAndAnyDocumentsWithoutCandidateWrites() throws Exception {
        byte[] messageBytes;
        byte[] anyBytes;
        try (var message = getClass().getResourceAsStream(
                "/xln/common/serializer/boot2-extended-baseline/protobuf-message-document.json");
             var any = getClass().getResourceAsStream(
                     "/xln/common/serializer/boot2-extended-baseline/protobuf-any-document.json")) {
            assertNotNull(message, "Missing original protobuf document fixture");
            assertNotNull(any, "Missing original Any document fixture");
            messageBytes = message.readAllBytes();
            anyBytes = any.readAllBytes();
        }
        assertEquals("aca2047a8e55ab0c75f11d06ab0e95c56b6a1c0a44a90c452a1c50f715a50bb7",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(messageBytes)));
        assertEquals("c9fd92c3bdf779fc0e50e0f6e3e169f4bbc47d52fc230919b2c5c5a3f1485340",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(anyBytes)));
        Document originalMessage = Document.parse(new String(messageBytes, StandardCharsets.UTF_8));
        Document originalAny = Document.parse(new String(anyBytes, StandardCharsets.UTF_8));
        Document original = new Document("_id", "historical").append("api", originalMessage).append("message", originalAny);
        String namespace = UUID.randomUUID().toString().replace("-", "");
        String database = "mongo_historical_" + namespace;
        String collection = "protobuf_" + namespace;
        GenericContainer<?> mongo = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withExposedPorts(27017)
                .withEnv("MONGO_INITDB_ROOT_USERNAME", USER)
                .withEnv("MONGO_INITDB_ROOT_PASSWORD", PASSWORD)
                .withReuse(false)
                .waitingFor(new WaitAllStrategy()
                        .withStrategy(Wait.forLogMessage(".*MongoDB init process complete; ready for start up\\..*\\n", 1))
                        .withStrategy(Wait.forListeningPort())
                        .withStrategy(Wait.forSuccessfulCommand("mongo --quiet "
                                + "'mongodb://127.0.0.1:27017/admin?serverSelectionTimeoutMS=2000&connectTimeoutMS=2000&socketTimeoutMS=2000' "
                                + "--username \"$MONGO_INITDB_ROOT_USERNAME\" --password \"$MONGO_INITDB_ROOT_PASSWORD\" "
                                + "--authenticationDatabase admin --eval 'quit(db.adminCommand({ping: 1}).ok === 1 ? 0 : 1)'")))
                .withStartupTimeout(Duration.ofSeconds(60));
        MongoClient probe = null;
        AnnotationConfigApplicationContext owningContext = null;
        try {
            mongo.start();
            var architecture = assertTimeoutPreemptively(DATABASE_DEADLINE,
                    () -> mongo.execInContainer("uname", "-m"));
            assertEquals(0, architecture.getExitCode());
            assertTrue(List.of("aarch64", "x86_64", "s390x").contains(architecture.getStdout().trim()),
                    "The exact Mongo 4.2.1 manifest must run on one of its published Linux architectures");
            String endpoint = mongo.getHost() + ":" + mongo.getMappedPort(27017);
            ConnectionString uri = new ConnectionString("mongodb://" + USER + ":" + PASSWORD + "@"
                    + endpoint + "/" + database + "?authSource=admin");
            MongoClientSettings probeSettings = MongoClientSettings.builder().applyConnectionString(uri)
                    .applyToClusterSettings(settings -> settings.serverSelectionTimeout(5, TimeUnit.SECONDS))
                    .applyToSocketSettings(settings -> settings.connectTimeout(5, TimeUnit.SECONDS)
                            .readTimeout(5, TimeUnit.SECONDS)).build();
            probe = MongoClients.create(probeSettings);
            assertExactBetaVersion(probe, database);
            var rawDatabase = probe.getDatabase(database);
            var rawCollection = rawDatabase.getCollection(collection);
            assertTimeoutPreemptively(DATABASE_DEADLINE, () -> {
                assertEquals(1.0, rawDatabase.runCommand(new Document("ping", 1)).getDouble("ok"));
                rawCollection.insertOne(original);
                assertEquals(original, rawCollection.find(new Document("_id", "historical")).first());
            });

            owningContext = context(endpoint, database);
            var service = owningContext.getBean(MongoService.class);
            var sync = service.getMongoTemplate("fixture");
            var reactive = service.getReactiveMongoTemplate("fixture");
            assertNotNull(sync);
            assertNotNull(reactive);
            // Sync has no protobuf conversion registration; its raw read is a storage control.
            assertTimeoutPreemptively(DATABASE_DEADLINE, () ->
                    assertEquals(original, sync.findById("historical", Document.class, collection)));

            ProtobufRecord restored = reactive.findById("historical", ProtobufRecord.class, collection)
                    .block(DATABASE_DEADLINE);
            assertNotNull(restored);
            assertEquals("historical", restored.id);
            Api.HttpApi expected = Api.HttpApi.newBuilder().setUrl("/historical").setMethod("POST")
                    .putHeader("fixture", "registered").setBody("synthetic-payload").build();
            assertEquals(expected, assertInstanceOf(Api.HttpApi.class, restored.api));
            Any restoredAny = assertInstanceOf(Any.class, restored.message);
            assertEquals("type.googleapis.com/xln.common.proto.api.HttpApi", restoredAny.getTypeUrl());
            assertEquals(expected, restoredAny.unpack(Api.HttpApi.class));
            assertTimeoutPreemptively(DATABASE_DEADLINE, () -> {
                Document stored = rawCollection.find(new Document("_id", "historical")).first();
                assertEquals(original, stored, "Owning reads must leave original nested documents unchanged");
                assertNotNull(stored);
                assertFalse(stored.containsKey("_class"));
            });
        } finally {
            var activeContext = owningContext;
            var activeProbe = probe;
            assertAll("independent historical Mongo cleanup",
                    () -> {
                        if (activeContext != null) {
                            assertTimeoutPreemptively(DATABASE_DEADLINE, activeContext::close);
                        }
                    },
                    () -> {
                        if (activeContext != null) {
                            assertFalse(activeContext.isActive());
                        }
                    },
                    () -> {
                        if (activeProbe != null) {
                            assertTimeoutPreemptively(DATABASE_DEADLINE, () -> activeProbe.getDatabase(database).drop());
                        }
                    },
                    () -> {
                        if (activeProbe != null) {
                            assertTimeoutPreemptively(DATABASE_DEADLINE, activeProbe::close);
                        }
                    },
                    () -> assertTimeoutPreemptively(Duration.ofSeconds(15), mongo::stop),
                    () -> assertFalse(mongo.isRunning(), "The private historical Mongo container must be stopped"));
        }
    }

    @Test
    public void mongo421SupportsOwningCrudQueriesIndexesProtobufAndClientCleanup() {
        String namespace = UUID.randomUUID().toString().replace("-", "");
        String database = "mongo_fixture_" + namespace;
        String syncCollection = "sync_" + namespace;
        String reactiveCollection = "reactive_" + namespace;
        String protobufCollection = "protobuf_" + namespace;
        String typedCollection = "typed_" + namespace;
        GenericContainer<?> mongo = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withExposedPorts(27017)
                .withEnv("MONGO_INITDB_ROOT_USERNAME", USER)
                .withEnv("MONGO_INITDB_ROOT_PASSWORD", PASSWORD)
                .withReuse(false)
                .waitingFor(new WaitAllStrategy()
                        .withStrategy(Wait.forLogMessage(".*MongoDB init process complete; ready for start up\\..*\\n", 1))
                        .withStrategy(Wait.forListeningPort())
                        .withStrategy(Wait.forSuccessfulCommand("mongo --quiet "
                                + "'mongodb://127.0.0.1:27017/admin?serverSelectionTimeoutMS=2000&connectTimeoutMS=2000&socketTimeoutMS=2000' "
                                + "--username \"$MONGO_INITDB_ROOT_USERNAME\" --password \"$MONGO_INITDB_ROOT_PASSWORD\" "
                                + "--authenticationDatabase admin --eval 'quit(db.adminCommand({ping: 1}).ok === 1 ? 0 : 1)'")))
                .withStartupTimeout(Duration.ofSeconds(60));
        try {
            mongo.start();
            var architecture = assertTimeoutPreemptively(DATABASE_DEADLINE,
                    () -> mongo.execInContainer("uname", "-m"));
            assertEquals(0, architecture.getExitCode());
            assertTrue(List.of("aarch64", "x86_64", "s390x").contains(architecture.getStdout().trim()),
                    "The exact Mongo 4.2.1 manifest must run on one of its published Linux architectures");
            String endpoint = mongo.getHost() + ":" + mongo.getMappedPort(27017);
            ConnectionString uri = new ConnectionString("mongodb://" + USER + ":" + PASSWORD + "@"
                    + endpoint + "/" + database + "?authSource=admin");
            MongoClientSettings probeSettings = MongoClientSettings.builder()
                    .applyConnectionString(uri)
                    .applyToClusterSettings(settings -> settings.serverSelectionTimeout(5, TimeUnit.SECONDS))
                    .applyToSocketSettings(settings -> settings.connectTimeout(5, TimeUnit.SECONDS)
                            .readTimeout(5, TimeUnit.SECONDS))
                    .build();
            try (MongoClient probe = MongoClients.create(probeSettings)) {
                assertExactBetaVersion(probe, database);
                assertTimeoutPreemptively(DATABASE_DEADLINE, () ->
                        assertEquals(1.0, probe.getDatabase(database).runCommand(new Document("ping", 1)).getDouble("ok")),
                        "The isolated Mongo server must answer an authenticated ping before testing MongoService");
                try (AnnotationConfigApplicationContext context = context(endpoint, database)) {
                    MongoService service = context.getBean(MongoService.class);
                    MongoTemplate sync = service.getMongoTemplate("fixture");
                    ReactiveMongoTemplate reactive = service.getReactiveMongoTemplate("fixture");
                    assertNotNull(sync);
                    assertNotNull(reactive);
                    assertSame(sync, service.getTemplate("fixture", MongoTemplate.class));
                    assertSame(sync, service.getSpringTemplate(MongoTemplate.class));
                    assertSame(reactive, service.getTemplate("fixture", ReactiveMongoTemplate.class));
                    assertSame(reactive, service.getSpringTemplate(ReactiveMongoTemplate.class));
                    assertNull(service.getMongoTemplate("absent"));
                    assertNull(service.getReactiveMongoTemplate("absent"));

                    assertTimeoutPreemptively(DATABASE_DEADLINE, () -> {
                        assertEquals(1.0, sync.executeCommand(new Document("ping", 1)).getDouble("ok"));
                        Query byId = Query.query(Criteria.where("_id").is("sync"));
                        sync.insert(new Document("_id", "sync").append("value", "before"), syncCollection);
                        Document inserted = sync.findOne(byId, Document.class, syncCollection);
                        assertNotNull(inserted);
                        assertEquals("before", inserted.getString("value"));
                        assertEquals(1, sync.updateFirst(byId, new Update().set("value", "after"), syncCollection)
                                .getModifiedCount());
                        Document updated = sync.findOne(byId, Document.class, syncCollection);
                        assertNotNull(updated);
                        assertEquals("after", updated.getString("value"));
                        assertEquals(1, sync.remove(byId, syncCollection).getDeletedCount());
                        assertEquals(0, sync.count(byId, syncCollection));
                        sync.indexOps(syncCollection).createIndex(new Index().on("uniqueValue", Sort.Direction.ASC).unique());
                        sync.insert(new Document("_id", "first").append("uniqueValue", "same"), syncCollection);
                        assertThrows(DuplicateKeyException.class, () -> sync.insert(
                                new Document("_id", "second").append("uniqueValue", "same"), syncCollection));
                        assertEquals(1, sync.count(new Query(), syncCollection));

                        sync.indexOps(typedCollection).createIndex(new Index().on("name", Sort.Direction.ASC).unique());
                        TypedRecord first = new TypedRecord();
                        first.name = "root";
                        first.children.put("child0", new TypedChild("first-child", 1));
                        assertNull(first.id);
                        sync.insert(first, typedCollection);
                        assertNotNull(first.id, "Owning typed insert must populate its generated ObjectId");

                        TypedRecord second = new TypedRecord();
                        second.name = "root2";
                        TypedChild child = new TypedChild("second-child", 2);
                        child.children.put("grandChild0", new TypedChild("grandchild", 3));
                        second.children.put("child0", child);
                        sync.insert(second, typedCollection);
                        assertNotNull(second.id);
                        assertNotEquals(first.id, second.id);
                        TypedRecord restoredTyped = sync.findOne(Query.query(Criteria.where("name").is("root2")),
                                TypedRecord.class, typedCollection);
                        assertNotNull(restoredTyped);
                        assertEquals(second.id, restoredTyped.id);
                        assertEquals("root2", restoredTyped.name);
                        assertEquals(1, restoredTyped.children.size());
                        TypedChild restoredChild = assertInstanceOf(TypedChild.class,
                                restoredTyped.children.get("child0"));
                        assertEquals("second-child", restoredChild.id);
                        assertEquals(2, restoredChild.type);
                        assertEquals(1, restoredChild.children.size());
                        TypedChild grandchild = assertInstanceOf(TypedChild.class,
                                restoredChild.children.get("grandChild0"));
                        assertEquals("grandchild", grandchild.id);
                        assertEquals(3, grandchild.type);
                        assertTrue(grandchild.children.isEmpty());
                        Document rawTyped = probe.getDatabase(database).getCollection(typedCollection)
                                .find(new Document("_id", second.id)).first();
                        assertNotNull(rawTyped);
                        assertEquals(second.id, rawTyped.getObjectId("_id"));
                        assertEquals("grandchild", rawTyped.get("children", Document.class)
                                .get("child0", Document.class).get("children", Document.class)
                                .get("grandChild0", Document.class).getString("_id"));
                        TypedRecord duplicate = new TypedRecord();
                        duplicate.name = "root2";
                        assertThrows(DuplicateKeyException.class, () -> sync.insert(duplicate, typedCollection));
                        assertEquals(2, sync.count(new Query(), typedCollection));
                    });

                    Document ping = reactive.executeCommand(new Document("ping", 1)).block(DATABASE_DEADLINE);
                    assertNotNull(ping);
                    assertEquals(1.0, ping.getDouble("ok"));
                    Query byId = Query.query(Criteria.where("_id").is("reactive"));
                    assertNotNull(reactive.insert(new Document("_id", "reactive").append("value", "before"),
                            reactiveCollection).block(DATABASE_DEADLINE));
                    Document inserted = reactive.findOne(byId, Document.class, reactiveCollection).block(DATABASE_DEADLINE);
                    assertNotNull(inserted);
                    assertEquals("before", inserted.getString("value"));
                    var update = reactive.updateFirst(byId, new Update().set("value", "after"), reactiveCollection)
                            .block(DATABASE_DEADLINE);
                    assertNotNull(update);
                    assertEquals(1, update.getModifiedCount());
                    Document updated = reactive.findOne(byId, Document.class, reactiveCollection).block(DATABASE_DEADLINE);
                    assertNotNull(updated);
                    assertEquals("after", updated.getString("value"));
                    var removal = reactive.remove(byId, reactiveCollection).block(DATABASE_DEADLINE);
                    assertNotNull(removal);
                    assertEquals(1, removal.getDeletedCount());
                    assertEquals(Long.valueOf(0), reactive.count(byId, reactiveCollection).block(DATABASE_DEADLINE));
                    assertNotNull(reactive.indexOps(reactiveCollection)
                            .createIndex(new Index().on("uniqueValue", Sort.Direction.ASC).unique()).block(DATABASE_DEADLINE));
                    assertNotNull(reactive.insert(new Document("_id", "first").append("uniqueValue", "same"),
                            reactiveCollection).block(DATABASE_DEADLINE));
                    assertThrows(DuplicateKeyException.class, () -> reactive.insert(
                            new Document("_id", "second").append("uniqueValue", "same"), reactiveCollection)
                            .block(DATABASE_DEADLINE));
                    assertEquals(Long.valueOf(1), reactive.count(new Query(), reactiveCollection).block(DATABASE_DEADLINE));

                    Api.HttpApi api = Api.HttpApi.newBuilder().setUrl("/container-fixture").setMethod("POST")
                            .putHeader("fixture", "registered").setBody("synthetic-payload").build();
                    ProtobufRecord original = new ProtobufRecord("protobuf", api, Any.pack(api));
                    assertNotNull(reactive.insert(original, protobufCollection).block(DATABASE_DEADLINE));
                    ProtobufRecord restored = reactive.findById(original.id, ProtobufRecord.class, protobufCollection)
                            .block(DATABASE_DEADLINE);
                    assertNotNull(restored);
                    assertEquals(original.id, restored.id);
                    assertEquals(original.api, restored.api);
                    assertEquals(original.message, restored.message);

                    context.close();
                    assertFalse(context.isActive());
                    assertTimeoutPreemptively(DATABASE_DEADLINE, () -> {
                        assertEquals(1.0, probe.getDatabase(database).runCommand(new Document("ping", 1)).getDouble("ok"));
                        ClientSessionException closed = assertThrows(ClientSessionException.class,
                                () -> sync.executeCommand(new Document("ping", 1)),
                                "The owning context must close the sync client while the server remains healthy");
                        assertEquals("state should be: open", assertInstanceOf(IllegalStateException.class,
                                closed.getCause()).getMessage());
                    });
                    IllegalStateException closed = assertThrows(IllegalStateException.class,
                            () -> reactive.executeCommand(new Document("ping", 1))
                                    .block(DATABASE_DEADLINE),
                            "The owning context must close the reactive client while the server remains healthy");
                    assertEquals("state should be: open", closed.getMessage());
                } finally {
                    assertTimeoutPreemptively(DATABASE_DEADLINE, () -> probe.getDatabase(database).drop());
                }
            }
        } finally {
            assertAll("independent exact beta Mongo cleanup",
                    () -> assertTimeoutPreemptively(Duration.ofSeconds(15), mongo::stop),
                    () -> assertFalse(mongo.isRunning(), "The manually owned beta Mongo container must be stopped"));
        }
    }

    private static void assertExactBetaVersion(MongoClient probe, String database) {
        assertTimeoutPreemptively(DATABASE_DEADLINE, () -> {
            Document build = probe.getDatabase(database).runCommand(new Document("buildInfo", 1));
            assertEquals("4.2.1", build.getString("version"), "Never substitute a newer Mongo server");
            Document handshake = probe.getDatabase(database).runCommand(new Document("isMaster", 1));
            assertEquals(8, handshake.getInteger("maxWireVersion"));
        });
    }

    private AnnotationConfigApplicationContext context(String endpoint, String database) {
        MongoConfig.MongoServerConfig server = new MongoConfig.MongoServerConfig();
        server.setEndPoint(new EndPoint("fixture", List.of(endpoint)));
        server.setUser(USER);
        server.setPw(PASSWORD);
        server.setDatabase(database);
        server.setConnectionTimeout(5000);
        server.setMinHostConnection(0);
        server.setReplSetName(null);
        server.setWriteConcern("1");
        server.setWriteAckTimeout(5000);
        server.setNonReactive(true);
        server.setReactive(true);
        MongoConfig config = new MongoConfig();
        config.setMongoConfigs(Map.of("fixture", server));
        config.setAutoConfigSpringTemplate("fixture");
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(MongoService.class, () -> new MongoService(config,
                new ProtobufService(List.of(new DefaultProtobufConfig()))));
        try {
            context.refresh();
            return context;
        } catch (RuntimeException failure) {
            context.close();
            throw failure;
        }
    }

    public static class TypedRecord {
        @Id
        public ObjectId id;
        public String name;
        public Map<String, TypedChild> children = new LinkedHashMap<>();
    }

    public static class TypedChild {
        public String id;
        public int type;
        public Map<String, TypedChild> children = new LinkedHashMap<>();

        public TypedChild() {
        }

        public TypedChild(String id, int type) {
            this.id = id;
            this.type = type;
        }
    }

    public static class ProtobufRecord {
        @Id
        public String id;
        public Api.HttpApi api;
        public Any message;

        public ProtobufRecord() {
        }

        public ProtobufRecord(String id, Api.HttpApi api, Any message) {
            this.id = id;
            this.api = api;
            this.message = message;
        }
    }
}
