package xln.common.kafka;

import com.github.dockerjava.api.command.InspectContainerResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.ConsumerGroupState;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import xln.common.config.KafkaConfig;
import xln.common.service.KafkaService;
import xln.common.service.ProtoLogService;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Explicit Kafka 2.1.1 compatibility baseline, not evidence of the deployed beta release.
 * Registry metadata checked 2026-11-03: wurstmeister/kafka:2.12-2.1.1 points at this index;
 * linux/amd64 child sha256:90a36897ac2bf12bf3abd5cb5fce9d4dc8b4a4aff9ed505d5bf6190aa5b858a2;
 * linux/arm64 child sha256:54713347b4358c4d7357c40f20742f5ebb0c4dd68571bab250b6151c7acc7d6c.
 * Both published configs declare Kafka 2.1.1, Scala 2.12, OpenJDK 11.0.15 and source revision
 * 901c084811fa9395f00af3c51e0ac6c32c697034. Runtime readiness/version checks remain mandatory.
 * Docker must provide one of these Linux architectures; emulation on other hosts is unqualified.
 * The second container runs the same distribution's bundled ZooKeeper, never a shared service.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
public class Kafka211CompatibilityContainerTest {
    private static final Logger log = LoggerFactory.getLogger(Kafka211CompatibilityContainerTest.class);
    private static final Duration OPERATION = Duration.ofSeconds(15);
    private static final String IMAGE = "wurstmeister/kafka@sha256:b5eb1d48bde956035b0a7ee90c923beffe8b951c4766a81333b6744f90b3426f";
    private static final LegacyBrokerFixture BROKER = new LegacyBrokerFixture();

    @BeforeAll
    static void startBrokerAndProveReadinessAndVersion() throws Exception {
        try {
            BROKER.start();
            assertTrue(Pattern.compile("Kafka version\\s*:\\s*2\\.1\\.1(?:\\s|$)")
                            .matcher(BROKER.broker.getLogs()).find(),
                    "The actual running server must report exact Kafka version 2.1.1");
            try (Admin admin = admin()) {
                var nodes = admin.describeCluster().nodes().get(10, TimeUnit.SECONDS);
                assertEquals(1, nodes.size(), "This baseline owns exactly one healthy broker");
                assertEquals(1, nodes.iterator().next().id());
            }
        } catch (Throwable failure) {
            try {
                BROKER.close();
            } catch (Throwable cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @AfterAll
    static void stopBrokerAndCoordinationResources() {
        BROKER.close();
    }

    @Test
    public void retryOncePreservesPartitionOrderAndNeverCommitsAcrossTheFailedRecord() throws Exception {
        String topic = topic(3);
        String group = "retry-" + UUID.randomUUID();
        try (ServiceFixture fixture = new ServiceFixture(group); Admin admin = admin()) {
            for (int partition = 0; partition < 3; partition++) {
                for (int index = 0; index < 3; index++) {
                    send(fixture.producer, new ProducerRecord<>(topic, partition, "key-" + partition, "value-" + index));
                }
            }
            Map<Integer, List<Long>> processed = new ConcurrentHashMap<>();
            Map<Integer, List<Long>> attempts = new ConcurrentHashMap<>();
            AtomicBoolean failOnce = new AtomicBoolean(true);
            CountDownLatch completed = new CountDownLatch(9);
            CompletableFuture<Throwable> unexpected = new CompletableFuture<>();
            Disposable subscription = fixture.service.<String, String>startSafeConsume("fixture", List.of(topic), record -> {
                attempts.computeIfAbsent(record.partition(), ignored -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(record.offset());
                if (record.partition() == 0 && record.offset() == 1 && failOnce.compareAndSet(true, false)) {
                    try {
                        var committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
                        var offset = committed.get(new TopicPartition(topic, 0));
                        assertNotNull(offset, "Offset zero was explicitly confirmed before this attempt");
                        assertEquals(1L, offset.offset(), "No later offset may be committed over the failed record");
                    } catch (Exception | AssertionError failure) {
                        unexpected.complete(failure);
                        throw new IllegalStateException(failure);
                    }
                    throw new IllegalArgumentException("deterministic retry-once fixture");
                }
                record.receiverOffset().commit().block(OPERATION);
                processed.computeIfAbsent(record.partition(), ignored -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(record.offset());
                completed.countDown();
            }, Duration.ofSeconds(1)).subscribe(ignored -> { }, unexpected::complete);
            try {
                assertTrue(completed.await(45, TimeUnit.SECONDS), "Every produced record must succeed before the deadline");
                assertFalse(unexpected.isDone());
                assertFalse(failOnce.get());
                for (int partition = 0; partition < 3; partition++) {
                    assertEquals(List.of(0L, 1L, 2L), processed.get(partition));
                }
                assertEquals(List.of(0L, 1L, 1L, 2L), attempts.get(0));
                var committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
                for (int partition = 0; partition < 3; partition++) {
                    assertEquals(3L, committed.get(new TopicPartition(topic, partition)).offset());
                }
            } finally {
                subscription.dispose();
                fixture.awaitNoConsumers();
            }
        }
    }

    @Test
    public void unacknowledgedRecordIsRedeliveredAndExplicitCommitIsBrokerVisible() throws Exception {
        String topic = topic(1);
        String group = "redelivery-" + UUID.randomUUID();
        try (ServiceFixture fixture = new ServiceFixture(group); Admin admin = admin()) {
            send(fixture.producer, new ProducerRecord<>(topic, "key", "unacknowledged"));
            KafkaRecord<String, String> first = fixture.service.<String, String>startConsume("fixture", List.of(topic)).next().block(OPERATION);
            assertNotNull(first);
            fixture.awaitNoConsumers();
            IllegalStateException closedCommit = assertThrowsExactly(IllegalStateException.class,
                    () -> first.receiverOffset().commit().block(OPERATION));
            assertEquals("Kafka offset belongs to a revoked or closed subscription", closedCommit.getMessage());
            assertNull(closedCommit.getCause(), "Closed-offset rejection must not be a blocking timeout");
            KafkaRecord<String, String> redelivered = fixture.service.<String, String>startConsume("fixture", List.of(topic))
                    .doOnNext(record -> record.receiverOffset().commit().block(OPERATION)).next().block(OPERATION);
            assertNotNull(redelivered);
            assertEquals(first.offset(), redelivered.offset());
            assertEquals(first.value(), redelivered.value());
            assertEquals(1L, admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                    .get(5, TimeUnit.SECONDS).get(new TopicPartition(topic, 0)).offset());
            fixture.awaitNoConsumers();
        }
    }

    @Test
    public void sameSubscriptionSurvivesBrokerRebalanceAndFencesRevokedOffsets() throws Exception {
        String topic = topic(2);
        String group = "rebalance-" + UUID.randomUUID();
        Set<TopicPartition> partitions = Set.of(new TopicPartition(topic, 0), new TopicPartition(topic, 1));
        try (ServiceFixture fixture = new ServiceFixture(group); Admin admin = admin()) {
            BlockingQueue<KafkaRecord<String, String>> originalRecords = new LinkedBlockingQueue<>();
            BlockingQueue<KafkaRecord<String, String>> joinedRecords = new LinkedBlockingQueue<>();
            CompletableFuture<Throwable> failure = new CompletableFuture<>();
            AtomicBoolean originalCompleted = new AtomicBoolean();
            Disposable original = fixture.service.<String, String>startConsume("fixture", List.of(topic))
                    .subscribe(originalRecords::add, failure::complete, () -> originalCompleted.set(true));
            Disposable joined = null;
            try {
                Map<String, Set<TopicPartition>> initialAssignment = awaitAssignments(admin, group, 1, partitions);
                String originalMember = initialAssignment.keySet().iterator().next();
                Object originalOwner = fixture.ownedConsumers().iterator().next();
                Map<Integer, KafkaRecord<String, String>> beforeJoin = new HashMap<>();
                for (int partition = 0; partition < 2; partition++) {
                    send(fixture.producer, new ProducerRecord<>(topic, partition, "key", "confirmed-before-join"));
                    KafkaRecord<String, String> record = nextRecord(originalRecords);
                    assertEquals(partition, record.partition());
                    assertEquals(0L, record.offset());
                    record.receiverOffset().commit().block(OPERATION);
                    beforeJoin.put(partition, record);
                }

                joined = fixture.service.<String, String>startConsume("fixture", List.of(topic))
                        .subscribe(joinedRecords::add, failure::complete);
                Map<String, Set<TopicPartition>> splitAssignment = awaitAssignments(admin, group, 2, partitions);
                assertNotNull(splitAssignment.get(originalMember), "The original broker member must remain in the group");
                assertEquals(1, splitAssignment.get(originalMember).size());
                TopicPartition retained = splitAssignment.get(originalMember).iterator().next();
                TopicPartition transferred = partitions.stream().filter(partition -> !partition.equals(retained))
                        .findFirst().orElseThrow();
                assertTrue(splitAssignment.entrySet().stream().anyMatch(member ->
                        !member.getKey().equals(originalMember) && member.getValue().equals(Set.of(transferred))),
                        "The broker must assign the transferred partition to the new group member");
                assertTrue(fixture.ownedConsumers().contains(originalOwner),
                        "The original native subscription must stay alive through the broker-driven rebalance");
                assertFalse(original.isDisposed());
                assertFalse(originalCompleted.get());
                KafkaRecord<String, String> stale = beforeJoin.get(transferred.partition());
                IllegalStateException revokedAcknowledgement = assertThrowsExactly(IllegalStateException.class,
                        stale.receiverOffset()::acknowledge);
                assertEquals("Kafka offset belongs to a revoked or closed subscription", revokedAcknowledgement.getMessage());
                assertNull(revokedAcknowledgement.getCause());
                IllegalStateException revokedCommit = assertThrowsExactly(IllegalStateException.class,
                        () -> stale.receiverOffset().commit().block(OPERATION));
                assertEquals("Kafka offset belongs to a revoked or closed subscription", revokedCommit.getMessage());
                assertNull(revokedCommit.getCause(), "Revoked-offset rejection must not be a blocking timeout");
                assertEquals(1L, admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                        .get(5, TimeUnit.SECONDS).get(transferred).offset(),
                        "A stale handle must not alter the broker-confirmed pre-rebalance offset");

                for (int partition = 0; partition < 2; partition++) {
                    send(fixture.producer, new ProducerRecord<>(topic, partition, "key", "while-split"));
                    KafkaRecord<String, String> record = nextRecord(
                            partition == retained.partition() ? originalRecords : joinedRecords);
                    assertEquals(partition, record.partition(), "New messages must follow the actual broker assignment");
                    assertEquals(1L, record.offset());
                    assertEquals("while-split", record.value());
                    record.receiverOffset().commit().block(OPERATION);
                }
                var splitOffsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
                for (TopicPartition partition : partitions) {
                    assertEquals(2L, splitOffsets.get(partition).offset());
                }

                joined.dispose();
                assertEquals(Map.of(originalMember, partitions), awaitAssignments(admin, group, 1, partitions));
                assertTrue(fixture.ownedConsumers().contains(originalOwner));
                assertFalse(original.isDisposed());
                assertFalse(originalCompleted.get());
                for (int partition = 0; partition < 2; partition++) {
                    send(fixture.producer, new ProducerRecord<>(topic, partition, "key", "after-leave"));
                    KafkaRecord<String, String> record = nextRecord(originalRecords);
                    assertEquals(partition, record.partition());
                    assertEquals(2L, record.offset());
                    assertEquals("after-leave", record.value());
                    record.receiverOffset().commit().block(OPERATION);
                }
                var finalOffsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
                for (TopicPartition partition : partitions) {
                    assertEquals(3L, finalOffsets.get(partition).offset());
                }
                assertFalse(failure.isDone(), () -> "Unexpected stream failure: " + failure.getNow(null));
                assertTrue(fixture.ownedConsumers().contains(originalOwner));
                assertFalse(original.isDisposed());
                assertFalse(originalCompleted.get());
            } finally {
                if (joined != null) {
                    joined.dispose();
                }
                original.dispose();
                fixture.awaitNoConsumers();
            }
        }
    }

    @Test
    public void laterCommitRemainsPendingUntilEarlierAcknowledgementThenConfirmsAtBroker() throws Exception {
        String topic = topic(1);
        String group = "acknowledgement-gap-" + UUID.randomUUID();
        TopicPartition partition = new TopicPartition(topic, 0);
        try (ServiceFixture fixture = new ServiceFixture(group); Admin admin = admin()) {
            send(fixture.producer, new ProducerRecord<>(topic, "key", "earlier"));
            send(fixture.producer, new ProducerRecord<>(topic, "key", "later"));
            BlockingQueue<KafkaRecord<String, String>> records = new LinkedBlockingQueue<>();
            CompletableFuture<Throwable> failure = new CompletableFuture<>();
            Disposable subscription = fixture.service.<String, String>startConsume("fixture", List.of(topic))
                    .subscribe(records::add, failure::complete);
            try {
                KafkaRecord<String, String> earlier = nextRecord(records);
                KafkaRecord<String, String> later = nextRecord(records);
                assertEquals(0L, earlier.offset());
                assertEquals(1L, later.offset());
                CompletableFuture<Void> confirmed = later.receiverOffset().commit().toFuture();
                assertThrows(java.util.concurrent.TimeoutException.class, () -> confirmed.get(600, TimeUnit.MILLISECONDS),
                        "Commit completion must wait for the earlier unacknowledged record");
                var beforeAcknowledgement = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                        .get(5, TimeUnit.SECONDS).get(partition);
                assertTrue(beforeAcknowledgement == null || beforeAcknowledgement.offset() <= 0,
                        "The broker must not commit across the earlier unacknowledged record");
                earlier.receiverOffset().acknowledge();
                confirmed.get(15, TimeUnit.SECONDS);
                assertEquals(2L, admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                        .get(5, TimeUnit.SECONDS).get(partition).offset(),
                        "The completed commit Mono must correspond to a broker-confirmed contiguous offset");
                assertFalse(failure.isDone(), () -> "Unexpected stream failure: " + failure.getNow(null));
            } finally {
                subscription.dispose();
                fixture.awaitNoConsumers();
            }
        }
    }

    private static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER.bootstrapServers(),
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000, AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10000));
    }

    private static Map<String, Set<TopicPartition>> awaitAssignments(Admin admin, String group, int memberCount,
                                                                     Set<TopicPartition> partitions) throws Exception {
        long deadline = System.nanoTime() + OPERATION.toNanos();
        Map<String, Set<TopicPartition>> observed = Map.of();
        while (System.nanoTime() < deadline) {
            try {
                var description = admin.describeConsumerGroups(List.of(group)).describedGroups().get(group)
                        .get(5, TimeUnit.SECONDS);
                Map<String, Set<TopicPartition>> current = new HashMap<>();
                Set<TopicPartition> assigned = new HashSet<>();
                boolean disjoint = true;
                for (var member : description.members()) {
                    Set<TopicPartition> owned = Set.copyOf(member.assignment().topicPartitions());
                    assertNull(current.put(member.consumerId(), owned), "The broker must identify each group member uniquely");
                    for (TopicPartition partition : owned) {
                        disjoint &= assigned.add(partition);
                    }
                }
                observed = current;
                if (description.state() == ConsumerGroupState.STABLE && current.size() == memberCount
                        && current.values().stream().allMatch(owned -> !owned.isEmpty())
                        && disjoint && assigned.equals(partitions)) {
                    return current;
                }
            } catch (ExecutionException failure) {
                if (!(failure.getCause() instanceof GroupIdNotFoundException)) {
                    throw failure;
                }
            }
        }
        throw new AssertionError("Broker assignment did not stabilize before the deadline: " + observed);
    }

    private static KafkaRecord<String, String> nextRecord(BlockingQueue<KafkaRecord<String, String>> received)
            throws InterruptedException {
        KafkaRecord<String, String> record = received.poll(OPERATION.toNanos(), TimeUnit.NANOSECONDS);
        assertNotNull(record, "Each assigned partition must make progress before the deadline");
        return record;
    }

    private static String topic(int partitions) throws Exception {
        String topic = "xln-kafka211-" + UUID.randomUUID();
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(topic, partitions, (short) 1))).all().get(10, TimeUnit.SECONDS);
            assertEquals(partitions, admin.describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS)
                    .get(topic).partitions().size());
        }
        return topic;
    }

    private static KafkaSendResult<Integer> send(KafkaProducer<String, Object> producer, ProducerRecord<String, Object> record) {
        KafkaSendResult<Integer> result = producer.send(Mono.just(KafkaSendRecord.create(record, 1))).blockLast(OPERATION);
        assertNotNull(result);
        assertNull(result.exception());
        assertNotNull(result.recordMetadata(), "Producer completion must carry the broker's append result");
        assertEquals(1, result.correlationMetadata());
        assertEquals(record.topic(), result.recordMetadata().topic());
        return result;
    }

    private static final class ServiceFixture implements AutoCloseable {
        final ProtoLogService log = mock(ProtoLogService.class);
        final KafkaService service;
        final KafkaProducer<String, Object> producer;

        ServiceFixture(String group) {
            KafkaConfig config = new KafkaConfig();
            KafkaConfig.KafkaProducerConfig producerConfig = new KafkaConfig.KafkaProducerConfig();
            producerConfig.setServerUrls(List.of(BROKER.bootstrapServers()));
            config.setProducerConfigs(Map.of("fixture", producerConfig));
            KafkaConfig.KafkaConsumerConfig consumerConfig = new KafkaConfig.KafkaConsumerConfig();
            consumerConfig.setServerUrls(List.of(BROKER.bootstrapServers()));
            consumerConfig.setGroupID(group);
            consumerConfig.setKeyDeserializer(StringDeserializer.class.getName());
            consumerConfig.setValueDeserializer(StringDeserializer.class.getName());
            consumerConfig.setAutoOffsetResetConfig("earliest");
            consumerConfig.setEnableAutoCommit(false);
            config.setConsumersConfigs(Map.of("fixture", consumerConfig));
            service = new KafkaService(config, log);
            try {
                ReflectionTestUtils.invokeMethod(service, "init");
                Map<?, ?> consumers = (Map<?, ?>) ReflectionTestUtils.getField(service, "consumerProps");
                assertEquals("classic", ((Map<?, ?>) consumers.get("fixture")).get("group.protocol"),
                        "The owning upgraded service must use the old broker's supported group protocol");
                producer = service.createProducer("fixture", "fixture", StringSerializer.class);
            } catch (RuntimeException | Error failure) {
                try {
                    ReflectionTestUtils.invokeMethod(service, "shutdown");
                } catch (RuntimeException | Error cleanupFailure) {
                    if (failure != cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
        }

        Set<?> ownedConsumers() {
            return (Set<?>) ReflectionTestUtils.getField(service, "consumers");
        }

        void awaitNoConsumers() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!((java.util.Set<?>) ReflectionTestUtils.getField(service, "consumers")).isEmpty()
                    && System.nanoTime() < deadline) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            assertTrue(((java.util.Set<?>) ReflectionTestUtils.getField(service, "consumers")).isEmpty(),
                    "Cancellation must finish stopping every owned listener container");
        }

        public void close() {
            ReflectionTestUtils.invokeMethod(service, "shutdown");
            awaitNoConsumers();
            assertTrue(((AtomicBoolean) ReflectionTestUtils.getField(producer, "closed")).get());
        }
    }

    private static final class LegacyBrokerFixture implements AutoCloseable {
        private final Network network = Network.newNetwork();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final GenericContainer<?> coordination = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withNetwork(network).withNetworkAliases("kafka211-zookeeper")
                .withReuse(false)
                .withEnv("KAFKA_HEAP_OPTS", "-Xms128m -Xmx256m")
                .withCopyToContainer(Transferable.of(("dataDir=/tmp/zookeeper-data\nclientPort=2181\n"
                        + "tickTime=2000\ninitLimit=5\nsyncLimit=2\n").getBytes(StandardCharsets.UTF_8)), "/tmp/zookeeper.properties")
                .withCommand("/opt/kafka/bin/zookeeper-server-start.sh", "/tmp/zookeeper.properties")
                .withLogConsumer(new Slf4jLogConsumer(log).withPrefix("kafka211-zookeeper"))
                .waitingFor(Wait.forLogMessage(".*binding to port.*2181.*\n", 1))
                .withStartupTimeout(Duration.ofSeconds(60));
        private final LegacyBroker broker = new LegacyBroker(network);

        void start() {
            log.info("Starting private Kafka 2.1.1 compatibility baseline with bundled ZooKeeper");
            coordination.start();
            broker.start();
        }

        String bootstrapServers() {
            return broker.getHost() + ":" + broker.getMappedPort(9092);
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            assertAll("attempt-all Kafka 2.1.1 fixture cleanup",
                    () -> broker.stop(),
                    () -> assertFalse(broker.isRunning(), "The isolated old broker must stop"),
                    () -> coordination.stop(),
                    () -> assertFalse(coordination.isRunning(), "The isolated ZooKeeper must stop"),
                    () -> network.close());
        }
    }

    private static final class LegacyBroker extends GenericContainer<LegacyBroker> {
        LegacyBroker(Network network) {
            super(DockerImageName.parse(IMAGE));
            withNetwork(network);
            withNetworkAliases("kafka211-broker");
            withReuse(false);
            withExposedPorts(9092);
            withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx512m");
            // Bounded startup handoff: Docker assigns the dynamic published port after creation.
            // Business readiness is the server-start log followed by a real upgraded-client Admin request.
            withCommand("/bin/sh", "-c", "attempt=0; while [ ! -s /tmp/testcontainers-kafka.properties ]; do "
                    + "attempt=$((attempt + 1)); [ $attempt -le 300 ] || exit 1; sleep 0.1; done; "
                    + "exec /opt/kafka/bin/kafka-server-start.sh /tmp/testcontainers-kafka.properties");
            withLogConsumer(new Slf4jLogConsumer(log).withPrefix("kafka211-broker"));
            waitingFor(Wait.forLogMessage(".*\\[KafkaServer id=1\\] started.*\n", 1));
            withStartupTimeout(Duration.ofSeconds(60));
        }

        @Override
        protected void containerIsStarting(InspectContainerResponse containerInfo) {
            super.containerIsStarting(containerInfo);
            String properties = "broker.id=1\n"
                    + "listeners=INTERNAL://0.0.0.0:9093,EXTERNAL://0.0.0.0:9092\n"
                    + "advertised.listeners=INTERNAL://kafka211-broker:9093,EXTERNAL://"
                    + getHost() + ":" + getMappedPort(9092) + "\n"
                    + "listener.security.protocol.map=INTERNAL:PLAINTEXT,EXTERNAL:PLAINTEXT\n"
                    + "inter.broker.listener.name=INTERNAL\n"
                    + "zookeeper.connect=kafka211-zookeeper:2181\n"
                    + "log.dirs=/tmp/kafka211-data\n"
                    + "offsets.topic.replication.factor=1\n"
                    + "transaction.state.log.replication.factor=1\n"
                    + "transaction.state.log.min.isr=1\n"
                    + "group.initial.rebalance.delay.ms=0\n"
                    + "auto.create.topics.enable=false\n"
                    + "delete.topic.enable=true\n";
            copyFileToContainer(Transferable.of(properties.getBytes(StandardCharsets.UTF_8)), "/tmp/testcontainers-kafka.properties");
        }
    }
}
