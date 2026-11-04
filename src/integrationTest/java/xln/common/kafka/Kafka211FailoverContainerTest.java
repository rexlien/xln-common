package xln.common.kafka;

import com.github.dockerjava.api.command.InspectContainerResponse;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.GroupState;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.errors.RetriableException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Representative isolated Kafka 2.1.1 failover, not a claim about beta membership or deployment support.
 * Uses the same pinned wurstmeister/kafka:2.12-2.1.1 index as Kafka211CompatibilityContainerTest:
 * linux/amd64 sha256:90a36897ac2bf12bf3abd5cb5fce9d4dc8b4a4aff9ed505d5bf6190aa5b858a2;
 * linux/arm64 sha256:54713347b4358c4d7357c40f20742f5ebb0c4dd68571bab250b6151c7acc7d6c.
 * Three brokers and bundled ZooKeeper use one private network, no reused state and dynamic host ports.
 * RF3/min-ISR2/acks=all are explicit test options, independently checked through upgraded-client Admin.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
public class Kafka211FailoverContainerTest {
    private static final Logger log = LoggerFactory.getLogger(Kafka211FailoverContainerTest.class);
    private static final Duration OPERATION = Duration.ofSeconds(15);
    private static final String IMAGE = "wurstmeister/kafka@sha256:b5eb1d48bde956035b0a7ee90c923beffe8b951c4766a81333b6744f90b3426f";
    private static final Set<Integer> ALL_BROKERS = Set.of(1, 2, 3);
    private static final String FENCED_OFFSET = "Kafka offset belongs to a revoked or closed subscription";

    @Test
    public void sameProducerAndConsumerRecoverAfterPartitionLeaderLoss() throws Exception {
        try (ClusterFixture cluster = new ClusterFixture()) {
            String topic = cluster.createTopic(1);
            String group = "leader-loss-" + UUID.randomUUID();
            TopicPartition partition = new TopicPartition(topic, 0);
            try (ServiceFixture fixture = new ServiceFixture(cluster, group); Admin admin = cluster.admin()) {
                BlockingQueue<KafkaRecord<String, String>> records = new LinkedBlockingQueue<>();
                CompletableFuture<Throwable> failure = new CompletableFuture<>();
                AtomicBoolean completed = new AtomicBoolean();
                Disposable subscription = fixture.service.<String, String>startConsume("fixture", List.of(topic))
                        .subscribe(records::add, failure::complete, () -> completed.set(true));
                try {
                    ConsumerGroupDescription beforeFailure = cluster.awaitGroup(admin, group, 1, Set.of(partition));
                    assertEquals(0L, send(fixture.producer, topic, 0, "before-leader-loss").recordMetadata().offset());
                    KafkaRecord<String, String> before = nextRecord(records);
                    assertRecord(before, partition, 0, "before-leader-loss");
                    before.receiverOffset().commit().block(OPERATION);
                    assertCommitted(admin, group, partition, 1);
                    ClientIdentity identity = fixture.identity();
                    Map<Integer, TopicPartitionInfo> initial = cluster.awaitReplication(admin, topic, ALL_BROKERS);
                    Map<Integer, TopicPartitionInfo> offsets = cluster.awaitReplication(admin, "__consumer_offsets", ALL_BROKERS);
                    int offsetsPartition = Utils.abs(group.hashCode()) % offsets.size();
                    assertEquals(beforeFailure.coordinator().id(), offsets.get(offsetsPartition).leader().id(),
                            "The observed group coordinator must lead the group's actual offsets partition");
                    int oldLeader = initial.get(0).leader().id();
                    cluster.phase("partition leader failure: stopping observed leader " + oldLeader);
                    cluster.stopBroker(oldLeader);
                    Set<Integer> survivors = cluster.liveBrokerIds();
                    cluster.awaitMembership(admin, survivors);
                    Map<Integer, TopicPartitionInfo> recovered = cluster.awaitReplication(admin, topic, survivors);
                    assertNotEquals(oldLeader, recovered.get(0).leader().id());
                    Map<Integer, TopicPartitionInfo> recoveredOffsets = cluster.awaitGroupOffsets(admin, group, survivors, false);
                    ConsumerGroupDescription recoveredGroup = cluster.awaitGroup(admin, group, 1, Set.of(partition));
                    assertEquals(recoveredOffsets.get(offsetsPartition).leader().id(), recoveredGroup.coordinator().id());
                    fixture.assertSameClients(identity, subscription, failure, completed);
                    cluster.phase("partition leader failure: same native producer and consumer deliver and confirm");
                    assertEquals(1L, send(fixture.producer, topic, 0, "after-leader-loss").recordMetadata().offset());
                    KafkaRecord<String, String> after = nextRecord(records);
                    assertRecord(after, partition, 1, "after-leader-loss");
                    after.receiverOffset().commit().block(OPERATION);
                    assertCommitted(admin, group, partition, 2);
                    cluster.awaitGroupOffsets(admin, group, survivors, true);
                    fixture.assertSameClients(identity, subscription, failure, completed);
                    assertEquals(survivors, nodeIds(cluster.awaitReplication(admin, topic, survivors).get(0).isr()));
                } finally {
                    subscription.dispose();
                    fixture.awaitNoConsumers();
                }
            }
        }
    }

    @Test
    public void sameSubscriptionRecoversAfterGroupCoordinatorLossWithoutSkippingUnacknowledgedRecord() throws Exception {
        try (ClusterFixture cluster = new ClusterFixture()) {
            String topic = cluster.createTopic(2);
            String group = cluster.groupWhoseCoordinatorIsDataFollower(topic);
            Set<TopicPartition> partitions = Set.of(new TopicPartition(topic, 0), new TopicPartition(topic, 1));
            try (ServiceFixture fixture = new ServiceFixture(cluster, group); Admin admin = cluster.admin()) {
                // Both partitions share a leader and are fully populated before subscription. The first
                // fetch can contain all six small records before async acknowledgments pause later polls.
                for (int partition = 0; partition < 2; partition++) {
                    for (int offset = 0; offset < 3; offset++) {
                        assertEquals(offset, send(fixture.producer, topic, partition, value(offset)).recordMetadata().offset());
                    }
                }
                BlockingQueue<KafkaRecord<String, String>> originalRecords = new LinkedBlockingQueue<>();
                BlockingQueue<KafkaRecord<String, String>> peerRecords = new LinkedBlockingQueue<>();
                CompletableFuture<Throwable> failure = new CompletableFuture<>();
                AtomicBoolean completed = new AtomicBoolean();
                Disposable original = fixture.service.<String, String>startConsume("fixture", List.of(topic))
                        .subscribe(originalRecords::add, failure::complete, () -> completed.set(true));
                Disposable peer = null;
                try {
                    ConsumerGroupDescription beforeFailure = cluster.awaitGroup(admin, group, 1, partitions);
                    Map<Integer, Map<Long, KafkaRecord<String, String>>> seeded = new HashMap<>();
                    for (int index = 0; index < 6; index++) {
                        KafkaRecord<String, String> record = nextRecord(originalRecords);
                        assertRecord(record, new TopicPartition(topic, record.partition()), record.offset(), value(record.offset()));
                        assertTrue(record.offset() >= 0 && record.offset() < 3);
                        assertNull(seeded.computeIfAbsent(record.partition(), ignored -> new HashMap<>())
                                .put(record.offset(), record), "Seed delivery must preserve unique partition offsets");
                    }
                    Map<Integer, CompletableFuture<Void>> pending = new HashMap<>();
                    for (int partition = 0; partition < 2; partition++) {
                        assertEquals(Set.of(0L, 1L, 2L), seeded.get(partition).keySet());
                        seeded.get(partition).get(0L).receiverOffset().commit().block(OPERATION);
                        assertCommitted(admin, group, new TopicPartition(topic, partition), 1);
                        pending.put(partition, seeded.get(partition).get(2L).receiverOffset().commit().toFuture());
                    }
                    assertPendingGap(pending);
                    ClientIdentity identity = fixture.identity();
                    Map<Integer, TopicPartitionInfo> initialData = cluster.awaitReplication(admin, topic, ALL_BROKERS);
                    Map<Integer, TopicPartitionInfo> offsets = cluster.awaitReplication(admin, "__consumer_offsets", ALL_BROKERS);
                    int coordinatorId = beforeFailure.coordinator().id();
                    int offsetsPartition = Utils.abs(group.hashCode()) % offsets.size();
                    assertEquals(coordinatorId, offsets.get(offsetsPartition).leader().id(),
                            "The observed group coordinator must lead the group's actual offsets partition");
                    Set<Integer> retainedLeaderPartitions = initialData.values().stream()
                            .filter(partition -> partition.leader().id() != coordinatorId)
                            .map(TopicPartitionInfo::partition).collect(Collectors.toSet());
                    assertEquals(Set.of(0, 1), retainedLeaderPartitions,
                            "This coordinator-loss fixture must exercise actual follower loss for both data partitions");
                    cluster.phase("coordinator failure: stopping observed coordinator " + coordinatorId
                            + "; retained data leaders=" + initialData.values().stream().map(partition -> partition.partition()
                            + ":" + partition.leader().id()).toList());
                    cluster.stopBroker(coordinatorId);
                    Set<Integer> survivors = cluster.liveBrokerIds();
                    cluster.awaitMembership(admin, survivors);
                    cluster.awaitReplication(admin, topic, survivors, retainedLeaderPartitions);
                    Map<Integer, TopicPartitionInfo> recoveredOffsets = cluster.awaitGroupOffsets(admin, group, survivors, true);
                    ConsumerGroupDescription recovered = cluster.awaitGroup(admin, group, 1, partitions);
                    assertNotEquals(coordinatorId, recovered.coordinator().id());
                    assertEquals(recoveredOffsets.get(offsetsPartition).leader().id(), recovered.coordinator().id());
                    fixture.assertSameClients(identity, original, failure, completed);
                    for (int partition = 0; partition < 2; partition++) {
                        assertCommitted(admin, group, new TopicPartition(topic, partition), 1);
                        assertNeverConfirmedAcrossGap(pending.get(partition));
                        assertEquals(3L, send(fixture.producer, topic, partition, value(3)).recordMetadata().offset());
                    }
                    cluster.awaitReplication(admin, topic, survivors);
                    cluster.phase("coordinator replacement observed; original subscription stable; unacked gaps remain at broker offset 1");

                    // Coordinator replacement need not revoke a stable group's assignments. Force a
                    // SEPARATE, explicitly labelled eager member rebalance to qualify replay/fencing.
                    String originalMember = recovered.members().iterator().next().consumerId();
                    cluster.phase("controlled member rebalance AFTER coordinator recovery: adding peer for replay");
                    peer = fixture.service.<String, String>startConsume("fixture", List.of(topic))
                            .subscribe(peerRecords::add, failure::complete);
                    ConsumerGroupDescription split = cluster.awaitGroup(admin, group, 2, partitions);
                    Map<String, Set<TopicPartition>> assignment = assignments(split);
                    assertEquals(1, assignment.get(originalMember).size());
                    TopicPartition retained = assignment.get(originalMember).iterator().next();
                    TopicPartition transferred = partitions.stream().filter(partition -> !partition.equals(retained))
                            .findFirst().orElseThrow();
                    assertTrue(assignment.entrySet().stream().anyMatch(entry -> !entry.getKey().equals(originalMember)
                            && entry.getValue().equals(Set.of(transferred))));
                    cluster.await("controlled member rebalance: original pending commits are revoked", () ->
                            pending.values().stream().allMatch(CompletableFuture::isDone) ? true : null);
                    for (int partition = 0; partition < 2; partition++) {
                        assertRevokedConfirmation(pending.get(partition));
                        assertFenced(seeded.get(partition).get(1L).receiverOffset()::acknowledge);
                        KafkaRecord<String, String> priorLater = seeded.get(partition).get(2L);
                        assertFenced(() -> priorLater.receiverOffset().commit().block(OPERATION));
                        assertCommitted(admin, group, new TopicPartition(topic, partition), 1);
                    }
                    for (long offset = 1; offset <= 3; offset++) {
                        KafkaRecord<String, String> replay = nextRecord(peerRecords);
                        assertRecord(replay, transferred, offset, value(offset));
                        replay.receiverOffset().commit().block(OPERATION);
                        assertCommitted(admin, group, transferred, offset + 1);
                    }
                    commitRetainedReplay(cluster, admin, group, retained, originalRecords);
                    fixture.assertSameClients(identity, original, failure, completed);
                    assertEquals(2, fixture.ownedConsumers().size(), "Peer joins must not replace the original native consumer");
                    peer.dispose();
                    cluster.awaitGroup(admin, group, 1, partitions);
                    cluster.await("controlled peer departure: only the same original native consumer remains", () ->
                            fixture.ownedConsumers().size() == 1 && fixture.ownedConsumers().contains(identity.owner()) ? true : null);
                    cluster.phase("same original subscription after coordinator failure and explicit replay barrier: final fresh delivery");
                    for (int partition = 0; partition < 2; partition++) {
                        assertEquals(4L, send(fixture.producer, topic, partition, value(4)).recordMetadata().offset());
                    }
                    Set<Integer> finalPartitions = new HashSet<>();
                    while (finalPartitions.size() < 2) {
                        KafkaRecord<String, String> record = nextRecord(originalRecords);
                        if (record.offset() < 4) {
                            assertFenced(() -> record.receiverOffset().commit().block(OPERATION));
                            continue;
                        }
                        assertRecord(record, new TopicPartition(topic, record.partition()), 4, value(4));
                        assertTrue(finalPartitions.add(record.partition()));
                        record.receiverOffset().commit().block(OPERATION);
                    }
                    for (TopicPartition partition : partitions) assertCommitted(admin, group, partition, 5);
                    fixture.assertSameClients(identity, original, failure, completed);
                    cluster.awaitReplication(admin, topic, survivors);
                    cluster.awaitGroupOffsets(admin, group, survivors, true);
                } finally {
                    if (peer != null) peer.dispose();
                    original.dispose();
                    fixture.awaitNoConsumers();
                }
            }
        }
    }

    private static void commitRetainedReplay(ClusterFixture cluster, Admin admin, String group, TopicPartition retained,
                                              BlockingQueue<KafkaRecord<String, String>> records) throws Exception {
        cluster.phase("controlled member rebalance: original subscription replays its retained partition from offset 1");
        long expected = 1;
        long deadline = System.nanoTime() + OPERATION.toNanos();
        while (expected <= 3 && System.nanoTime() < deadline) {
            KafkaRecord<String, String> record = records.poll(100, TimeUnit.MILLISECONDS);
            if (record == null) continue;
            if (record.partition() != retained.partition()) {
                assertFenced(() -> record.receiverOffset().commit().block(OPERATION));
                continue;
            }
            assertRecord(record, retained, record.offset(), value(record.offset()));
            try {
                record.receiverOffset().commit().block(OPERATION);
            } catch (IllegalStateException rejection) {
                assertFencedFailure(rejection);
                continue;
            }
            assertEquals(expected, record.offset(), "A current assignment must replay the first uncommitted offset before any later record");
            assertCommitted(admin, group, retained, ++expected);
        }
        assertEquals(4L, expected, "Original subscription must replay/confirm every retained record before the deadline");
    }

    private static void assertPendingGap(Map<Integer, CompletableFuture<Void>> pending) {
        pending.values().forEach(confirmation -> assertFalse(confirmation.isDone(),
                "A later commit cannot confirm while offset one is unacknowledged"));
    }

    private static void assertNeverConfirmedAcrossGap(CompletableFuture<Void> confirmation) throws Exception {
        if (confirmation.isDone()) {
            assertRevokedConfirmation(confirmation);
        }
    }

    private static void assertRevokedConfirmation(CompletableFuture<Void> confirmation) {
        ExecutionException rejection = assertThrowsExactly(ExecutionException.class,
                () -> confirmation.get(OPERATION.toMillis(), TimeUnit.MILLISECONDS));
        IllegalStateException cause = assertInstanceOf(IllegalStateException.class, rejection.getCause());
        assertEquals("Kafka partition assignment was revoked", cause.getMessage());
        assertNull(cause.getCause(), "A timeout or transport failure cannot qualify assignment fencing");
    }

    private static void assertFenced(Executable operation) {
        assertFencedFailure(assertThrowsExactly(IllegalStateException.class, operation));
    }

    private static void assertFencedFailure(IllegalStateException rejection) {
        assertEquals(FENCED_OFFSET, rejection.getMessage());
        assertNull(rejection.getCause(), "A Reactor blocking timeout must never count as the owning offset rejection");
    }

    private static String value(long offset) {
        return switch ((int) offset) {
            case 0 -> "confirmed-baseline";
            case 1 -> "unacknowledged-gap";
            case 2 -> "pending-later-commit";
            case 3 -> "fresh-after-coordinator-replacement";
            case 4 -> "fresh-after-explicit-peer-departure";
            default -> throw new AssertionError("Unexpected fixture offset " + offset);
        };
    }

    private static KafkaSendResult<Integer> send(KafkaProducer<String, Object> producer, String topic, int partition, String value) {
        KafkaSendResult<Integer> result = producer.send(Mono.just(KafkaSendRecord.create(
                new ProducerRecord<String, Object>(topic, partition, "key-" + partition, value), partition))).blockLast(OPERATION);
        assertNotNull(result);
        assertNull(result.exception());
        assertNotNull(result.recordMetadata());
        assertEquals(partition, result.correlationMetadata());
        assertEquals(topic, result.recordMetadata().topic());
        assertEquals(partition, result.recordMetadata().partition());
        return result;
    }

    private static KafkaRecord<String, String> nextRecord(BlockingQueue<KafkaRecord<String, String>> records) throws InterruptedException {
        KafkaRecord<String, String> record = records.poll(OPERATION.toMillis(), TimeUnit.MILLISECONDS);
        assertNotNull(record, "The same owning subscription must deliver before the bounded deadline");
        return record;
    }

    private static void assertRecord(KafkaRecord<String, String> record, TopicPartition partition, long offset, String value) {
        assertEquals(partition.topic(), record.topic());
        assertEquals(partition.partition(), record.partition());
        assertEquals(offset, record.offset());
        assertEquals(value, record.value());
        assertEquals("key-" + partition.partition(), record.key());
    }

    private static void assertCommitted(Admin admin, String group, TopicPartition partition, long expected) throws Exception {
        var committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS).get(partition);
        assertNotNull(committed, "The confirmed commit must exist at the broker");
        assertEquals(expected, committed.offset(), "Broker state must match the exact confirmed contiguous offset");
    }

    private static Set<Integer> nodeIds(Collection<Node> nodes) {
        return nodes.stream().map(Node::id).collect(Collectors.toSet());
    }

    private static Map<String, Set<TopicPartition>> assignments(ConsumerGroupDescription description) {
        Map<String, Set<TopicPartition>> result = new HashMap<>();
        description.members().forEach(member -> assertNull(result.put(member.consumerId(), Set.copyOf(member.assignment().topicPartitions()))));
        return result;
    }

    private record ClientIdentity(Object owner, Object nativeConsumer, Object nativeProducer) { }

    private static final class ServiceFixture implements AutoCloseable {
        private final ClusterFixture cluster;
        private final KafkaService service;
        private final KafkaProducer<String, Object> producer;

        ServiceFixture(ClusterFixture cluster, String group) {
            this.cluster = cluster;
            KafkaConfig config = new KafkaConfig();
            KafkaConfig.KafkaProducerConfig producerConfig = new KafkaConfig.KafkaProducerConfig();
            producerConfig.setServerUrls(cluster.bootstrapServers());
            producerConfig.setAcks("all");
            producerConfig.setRequestTimeout(5000);
            producerConfig.setRetryCount(10);
            config.setProducerConfigs(Map.of("fixture", producerConfig));
            KafkaConfig.KafkaConsumerConfig consumerConfig = new KafkaConfig.KafkaConsumerConfig();
            consumerConfig.setServerUrls(cluster.bootstrapServers());
            consumerConfig.setGroupID(group);
            consumerConfig.setKeyDeserializer(StringDeserializer.class.getName());
            consumerConfig.setValueDeserializer(StringDeserializer.class.getName());
            consumerConfig.setAutoOffsetResetConfig("earliest");
            consumerConfig.setEnableAutoCommit(false);
            config.setConsumersConfigs(Map.of("fixture", consumerConfig));
            service = new KafkaService(config, mock(ProtoLogService.class));
            try {
                ReflectionTestUtils.invokeMethod(service, "init");
                Map<?, ?> consumers = (Map<?, ?>) ReflectionTestUtils.getField(service, "consumerProps");
                assertEquals("classic", ((Map<?, ?>) consumers.get("fixture")).get("group.protocol"));
                producer = service.createProducer("fixture", "fixture", StringSerializer.class);
            } catch (RuntimeException | Error failure) {
                try {
                    ReflectionTestUtils.invokeMethod(service, "shutdown");
                } catch (RuntimeException | Error cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        Set<?> ownedConsumers() {
            return (Set<?>) ReflectionTestUtils.getField(service, "consumers");
        }

        private Object nativeProducer() {
            Object factory = ReflectionTestUtils.getField(producer, "factory");
            Object cached = ReflectionTestUtils.getField(factory, "producer");
            assertNotNull(cached, "The owning Spring factory must retain its actual producer");
            return ReflectionTestUtils.getField(cached, "delegate");
        }

        ClientIdentity identity() {
            assertEquals(1, ownedConsumers().size());
            Object owner = ownedConsumers().iterator().next();
            Object consumer = ReflectionTestUtils.getField(owner, "consumer");
            assertNotNull(consumer);
            Object producer = nativeProducer();
            assertNotNull(producer);
            return new ClientIdentity(owner, consumer, producer);
        }

        void assertSameClients(ClientIdentity identity, Disposable subscription, CompletableFuture<Throwable> failure,
                               AtomicBoolean completed) {
            assertTrue(ownedConsumers().contains(identity.owner()), "The actual original subscription owner must survive");
            assertSame(identity.nativeConsumer(), ReflectionTestUtils.getField(identity.owner(), "consumer"));
            assertSame(identity.nativeProducer(), nativeProducer(), "Broker failover must not replace the actual producer");
            assertFalse(subscription.isDisposed());
            assertFalse(completed.get());
            assertFalse(failure.isDone(), () -> "Unexpected owning-stream failure: " + failure.getNow(null));
        }

        void awaitNoConsumers() throws Exception {
            cluster.await("owning listener cancellation", () -> ownedConsumers().isEmpty() ? true : null);
        }

        @Override
        public void close() {
            assertAll("attempt-all owning Kafka client cleanup",
                    () -> ReflectionTestUtils.invokeMethod(service, "shutdown"),
                    this::awaitNoConsumers,
                    () -> assertTrue(((AtomicBoolean) ReflectionTestUtils.getField(producer, "closed")).get()));
        }
    }

    @FunctionalInterface
    private interface Observation<T> { T get() throws Exception; }

    private static final class ClusterFixture implements AutoCloseable {
        private final Network network = Network.newNetwork();
        private final ScheduledExecutorService progress = Executors.newSingleThreadScheduledExecutor(task ->
                new Thread(task, "kafka211-failover-progress"));
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile String phase = "creating private three-broker fixture";
        private final GenericContainer<?> coordination = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withNetwork(network).withNetworkAliases("failover-zookeeper").withReuse(false)
                .withEnv("KAFKA_HEAP_OPTS", "-Xms128m -Xmx256m")
                .withCopyToContainer(Transferable.of("dataDir=/tmp/zookeeper-data\nclientPort=2181\ntickTime=2000\ninitLimit=5\nsyncLimit=2\n"), "/tmp/zookeeper.properties")
                .withCommand("/opt/kafka/bin/zookeeper-server-start.sh", "/tmp/zookeeper.properties")
                .withLogConsumer(new Slf4jLogConsumer(log).withPrefix("failover-zookeeper"))
                .waitingFor(Wait.forLogMessage(".*binding to port.*2181.*\n", 1))
                .withStartupTimeout(Duration.ofSeconds(60));
        private final Map<Integer, Broker> brokers = new LinkedHashMap<>();
        private final Set<Integer> stopped = new HashSet<>();

        ClusterFixture() throws Exception {
            for (int id : List.of(1, 2, 3)) brokers.put(id, new Broker(network, id));
            try {
                progress.scheduleAtFixedRate(() -> log.info("Kafka 2.1.1 failover progress: {}", phase), 0, 5, TimeUnit.SECONDS);
                phase("starting private ZooKeeper");
                coordination.start();
                for (Broker broker : brokers.values()) {
                    phase("starting private broker " + broker.id);
                    broker.start();
                    assertTrue(broker.getLogs().matches("(?s).*Kafka version\\s*:\\s*2\\.1\\.1(?:\\s|$).*"),
                            "Every actual broker must report exact Kafka 2.1.1");
                }
                try (Admin admin = admin()) {
                    awaitMembership(admin, ALL_BROKERS);
                }
                for (Broker broker : brokers.values()) {
                    try (Admin direct = admin(List.of(broker.bootstrapServer()))) {
                        awaitMembership(direct, ALL_BROKERS);
                    }
                }
            } catch (Throwable failure) {
                try { close(); } catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        void phase(String next) {
            phase = next;
            log.info("Kafka 2.1.1 failover phase: {}", next);
        }

        List<String> bootstrapServers() {
            return brokers.values().stream().map(Broker::bootstrapServer).toList();
        }

        Admin admin() { return admin(bootstrapServers()); }

        private Admin admin(List<String> bootstrap) {
            return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, String.join(",", bootstrap),
                    AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000, AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000));
        }

        String createTopic(int partitionCount) throws Exception {
            String topic = "xln-kafka211-failover-" + UUID.randomUUID();
            Map<Integer, List<Integer>> replicas = new LinkedHashMap<>();
            for (int partition = 0; partition < partitionCount; partition++) replicas.put(partition, List.of(1, 2, 3));
            phase("creating RF3 topic " + topic);
            try (Admin admin = admin()) {
                admin.createTopics(List.of(new NewTopic(topic, replicas).configs(Map.of("min.insync.replicas", "2"))))
                        .all().get(10, TimeUnit.SECONDS);
                Map<Integer, TopicPartitionInfo> observed = awaitReplication(admin, topic, ALL_BROKERS);
                assertEquals(partitionCount, observed.size());
                assertEquals(1, observed.values().stream().map(partition -> partition.leader().id()).distinct().count(),
                        "Seeded partitions must share an observed leader before async-ack consumption");
            }
            return topic;
        }

        String groupWhoseCoordinatorIsDataFollower(String topic) throws Exception {
            try (Admin admin = admin()) {
                Set<Integer> dataLeaders = awaitReplication(admin, topic, ALL_BROKERS).values().stream()
                        .map(partition -> partition.leader().id()).collect(Collectors.toSet());
                assertEquals(1, dataLeaders.size());
                String prefix = "coordinator-loss-" + UUID.randomUUID() + "-";
                // FindCoordinator creates the broker's internal offsets topic. This read-only
                // lookup never joins a group or writes an offset, and finishes before service init.
                await("initializing internal offsets topic through private Admin lookup", () ->
                        admin.listConsumerGroupOffsets(prefix + "bootstrap").partitionsToOffsetAndMetadata()
                                .get(5, TimeUnit.SECONDS));
                Map<Integer, TopicPartitionInfo> offsets = awaitReplication(admin, "__consumer_offsets", ALL_BROKERS);
                assertEquals(3, offsets.size(), "The bounded group suffix selection uses the fixture's three offsets partitions");
                int target = offsets.values().stream().filter(partition -> !dataLeaders.contains(partition.leader().id()))
                        .mapToInt(TopicPartitionInfo::partition).min().orElseThrow(() ->
                                new AssertionError("An observed offsets leader must be a follower of the data partitions"));
                // Single decimal suffixes have consecutive Java hashes and cover all three buckets.
                for (int suffix = 0; suffix < 10; suffix++) {
                    String group = prefix + suffix;
                    if (Utils.abs(group.hashCode()) % offsets.size() == target) {
                        phase("selected private group " + group + " owning offsets partition=" + target
                                + " coordinator=" + offsets.get(target).leader().id() + " data leaders=" + dataLeaders);
                        return group;
                    }
                }
                throw new AssertionError("Bounded deterministic group suffix selection did not cover the observed offsets partition");
            }
        }

        void stopBroker(int id) {
            assertTrue(ALL_BROKERS.contains(id));
            assertTrue(stopped.isEmpty(), "Each case loses exactly one observed broker");
            Broker broker = brokers.get(id);
            assertTrue(broker.isRunning());
            assertTimeoutPreemptively(OPERATION, broker::stop);
            assertFalse(broker.isRunning(), "The observed broker process must actually stop");
            stopped.add(id);
        }

        Set<Integer> liveBrokerIds() {
            Set<Integer> live = new HashSet<>(ALL_BROKERS);
            live.removeAll(stopped);
            assertEquals(2, live.size());
            return live;
        }

        void awaitMembership(Admin admin, Set<Integer> expected) throws Exception {
            await("observed broker membership " + expected, () -> {
                Set<Integer> observed = nodeIds(admin.describeCluster().nodes().get(5, TimeUnit.SECONDS));
                return observed.equals(expected) ? observed : null;
            });
        }

        Map<Integer, TopicPartitionInfo> awaitReplication(Admin admin, String topic, Set<Integer> requiredIsr) throws Exception {
            return awaitReplication(admin, topic, requiredIsr, Set.of());
        }

        Map<Integer, TopicPartitionInfo> awaitReplication(Admin admin, String topic, Set<Integer> requiredIsr,
                                                         Set<Integer> retainedLeaderPartitions) throws Exception {
            String[] lastSnapshot = {null};
            return await("observed RF3 / ISR " + requiredIsr + " for " + topic
                    + "; retained-leader partitions permitting equal-LEO follower ISR=" + retainedLeaderPartitions, () -> {
                TopicDescription description = admin.describeTopics(List.of(topic)).allTopicNames().get(5, TimeUnit.SECONDS).get(topic);
                String snapshot = description.toString();
                if (!snapshot.equals(lastSnapshot[0])) {
                    log.info("Kafka 2.1.1 replication metadata: {}", snapshot);
                    lastSnapshot[0] = snapshot;
                }
                Map<Integer, TopicPartitionInfo> result = new HashMap<>();
                for (TopicPartitionInfo partition : description.partitions()) {
                    assertEquals(ALL_BROKERS, nodeIds(partition.replicas()), "The real assignment must retain all three replicas");
                    Set<Integer> observedIsr = nodeIds(partition.isr());
                    boolean replicated = retainedLeaderPartitions.contains(partition.partition())
                            ? observedIsr.containsAll(requiredIsr) : observedIsr.equals(requiredIsr);
                    if (partition.leader() == null || !requiredIsr.contains(partition.leader().id())
                            || !replicated) return null;
                    result.put(partition.partition(), partition);
                }
                return result.isEmpty() ? null : result;
            });
        }

        Map<Integer, TopicPartitionInfo> awaitGroupOffsets(Admin admin, String group, Set<Integer> survivors,
                                                         boolean exactIsr) throws Exception {
            String[] lastSnapshot = {null};
            return await("owning group offsets live leader / " + (exactIsr ? "exact" : "containing") + " ISR " + survivors, () -> {
                TopicDescription description = admin.describeTopics(List.of("__consumer_offsets"))
                        .allTopicNames().get(5, TimeUnit.SECONDS).get("__consumer_offsets");
                Map<Integer, TopicPartitionInfo> result = new HashMap<>();
                for (TopicPartitionInfo partition : description.partitions()) {
                    assertEquals(ALL_BROKERS, nodeIds(partition.replicas()), "Every offsets partition must retain RF3 assignment");
                    result.put(partition.partition(), partition);
                }
                assertFalse(result.isEmpty());
                int owningPartition = Utils.abs(group.hashCode()) % result.size();
                String snapshot = description.partitions().stream().map(partition -> "partition=" + partition.partition()
                        + " leader=" + (partition.leader() == null ? "none" : partition.leader().id())
                        + " replicas=" + nodeIds(partition.replicas()) + " ISR=" + nodeIds(partition.isr()))
                        .collect(Collectors.joining("; "));
                if (!snapshot.equals(lastSnapshot[0])) {
                    log.info("Kafka 2.1.1 offsets metadata: group={} owningPartition={} {}", group, owningPartition, snapshot);
                    lastSnapshot[0] = snapshot;
                }
                TopicPartitionInfo owner = result.get(owningPartition);
                assertNotNull(owner);
                Set<Integer> observedIsr = nodeIds(owner.isr());
                // Kafka 2.1.1 Partition.getOutOfSyncReplicas retains stopped replicas at equal LEO.
                // Before fresh traffic, require both live replicas; after the actual offset write,
                // require their exact ISR. Idle unrelated partitions are observed, not recovery gates.
                return owner.leader() != null && survivors.contains(owner.leader().id())
                        && (exactIsr ? observedIsr.equals(survivors) : observedIsr.containsAll(survivors)) ? result : null;
            });
        }

        ConsumerGroupDescription awaitGroup(Admin admin, String group, int members, Set<TopicPartition> partitions) throws Exception {
            return await("stable original group after broker/member transition: " + group + " members=" + members, () -> {
                ConsumerGroupDescription description = admin.describeConsumerGroups(List.of(group)).describedGroups().get(group)
                        .get(5, TimeUnit.SECONDS);
                Map<String, Set<TopicPartition>> assignment = assignments(description);
                Set<TopicPartition> assigned = new HashSet<>();
                boolean disjoint = true;
                for (Set<TopicPartition> owned : assignment.values()) {
                    if (owned.isEmpty()) return null;
                    for (TopicPartition partition : owned) disjoint &= assigned.add(partition);
                }
                return description.groupState() == GroupState.STABLE && assignment.size() == members && disjoint
                        && assigned.equals(partitions) && !stopped.contains(description.coordinator().id()) ? description : null;
            });
        }

        <T> T await(String nextPhase, Observation<T> observation) throws Exception {
            phase(nextPhase);
            long deadline = System.nanoTime() + OPERATION.toNanos();
            Exception lastFailure = null;
            while (System.nanoTime() < deadline) {
                try {
                    T observed = observation.get();
                    if (observed != null) return observed;
                } catch (ExecutionException failure) {
                    if (!(failure.getCause() instanceof RetriableException)
                            && !(failure.getCause() instanceof GroupIdNotFoundException)) throw failure;
                    lastFailure = failure;
                } catch (TimeoutException failure) {
                    lastFailure = failure;
                }
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException(nextPhase);
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            }
            throw new AssertionError("Bounded Kafka phase did not complete: " + nextPhase, lastFailure);
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            phase("attempt-all clients-complete private fixture teardown");
            List<Executable> cleanup = new ArrayList<>();
            brokers.values().forEach(broker -> {
                cleanup.add(() -> assertTimeoutPreemptively(OPERATION, broker::stop));
                cleanup.add(() -> assertFalse(broker.isRunning()));
            });
            cleanup.add(() -> assertTimeoutPreemptively(OPERATION, coordination::stop));
            cleanup.add(() -> assertFalse(coordination.isRunning()));
            cleanup.add(() -> assertTimeoutPreemptively(OPERATION, network::close));
            cleanup.add(() -> progress.shutdownNow());
            cleanup.add(() -> assertTrue(progress.awaitTermination(2, TimeUnit.SECONDS)));
            assertAll("attempt-all three-broker Kafka cleanup", cleanup.stream());
        }
    }

    private static final class Broker extends GenericContainer<Broker> {
        private final int id;

        Broker(Network network, int id) {
            super(DockerImageName.parse(IMAGE));
            this.id = id;
            withNetwork(network);
            withNetworkAliases(alias());
            withReuse(false);
            withExposedPorts(9092);
            withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx512m");
            withCommand("/bin/sh", "-c", "attempt=0; while [ ! -s /tmp/testcontainers-kafka.properties ]; do "
                    + "attempt=$((attempt + 1)); [ $attempt -le 300 ] || exit 1; sleep 0.1; done; "
                    + "exec /opt/kafka/bin/kafka-server-start.sh /tmp/testcontainers-kafka.properties");
            withLogConsumer(new Slf4jLogConsumer(log).withPrefix("failover-broker-" + id));
            waitingFor(Wait.forLogMessage(".*\\[KafkaServer id=" + id + "\\] started.*\n", 1));
            withStartupTimeout(Duration.ofSeconds(60));
        }

        private String alias() { return "failover-broker-" + id; }

        String bootstrapServer() { return getHost() + ":" + getMappedPort(9092); }

        @Override
        protected void containerIsStarting(InspectContainerResponse containerInfo) {
            super.containerIsStarting(containerInfo);
            String properties = "broker.id=" + id + "\n"
                    + "listeners=INTERNAL://0.0.0.0:9093,EXTERNAL://0.0.0.0:9092\n"
                    + "advertised.listeners=INTERNAL://" + alias() + ":9093,EXTERNAL://" + bootstrapServer() + "\n"
                    + "listener.security.protocol.map=INTERNAL:PLAINTEXT,EXTERNAL:PLAINTEXT\n"
                    + "inter.broker.listener.name=INTERNAL\n"
                    + "zookeeper.connect=failover-zookeeper:2181\n"
                    + "log.dirs=/tmp/kafka211-data\n"
                    + "default.replication.factor=3\nmin.insync.replicas=2\n"
                    + "offsets.topic.replication.factor=3\noffsets.topic.num.partitions=3\n"
                    + "transaction.state.log.replication.factor=3\ntransaction.state.log.min.isr=2\n"
                    + "group.initial.rebalance.delay.ms=0\nauto.create.topics.enable=false\ndelete.topic.enable=true\n";
            copyFileToContainer(Transferable.of(properties), "/tmp/testcontainers-kafka.properties");
        }
    }
}
