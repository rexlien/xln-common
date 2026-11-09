package xln.common.kafka;

import com.google.protobuf.Any;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.ConsumerGroupState;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.Utils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.reactivestreams.Subscription;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import xln.common.config.KafkaConfig;
import xln.common.proto.command.Command;
import xln.common.serializer.ProtoKafkaDeserializer;
import xln.common.serializer.ProtoKafkaSerializer;
import xln.common.service.KafkaService;
import xln.common.service.ProtoLogService;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@Timeout(value = 90, unit = TimeUnit.SECONDS)
public class KafkaServiceContainerTest {
    private static final Duration OPERATION = Duration.ofSeconds(15);
    private static final KafkaContainer BROKER = new KafkaContainer(DockerImageName.parse(
            "apache/kafka@sha256:1213eb3943d551e5ed1fca7a4e109001cee35770b66a02a0c37a8964efe09b69"))
            .withReuse(false).withStartupTimeout(Duration.ofSeconds(60));

    @BeforeAll
    static void startBrokerAndProveReadiness() throws Exception {
        try {
            BROKER.start();
            try (Admin admin = admin()) {
                assertFalse(admin.describeCluster().nodes().get(10, TimeUnit.SECONDS).isEmpty(),
                        "The isolated broker must answer Admin requests before testing KafkaService");
            }
        } catch (Throwable failure) {
            BROKER.stop();
            throw failure;
        }
    }

    @AfterAll
    static void stopBroker() {
        BROKER.stop();
        assertFalse(BROKER.isRunning(), "The owned Kafka container must stop after the suite");
    }

    @Test
    public void retryOncePreservesPartitionOrderAndNeverCommitsAcrossTheFailedRecord() throws Exception {
        String topic = topic(3);
        String group = "retry-" + UUID.randomUUID();
        try (ServiceFixture fixture = new ServiceFixture(group, false); Admin admin = admin()) {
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
        try (ServiceFixture fixture = new ServiceFixture(group, false); Admin admin = admin()) {
            send(fixture.producer, new ProducerRecord<>(topic, "key", "unacknowledged"));
            KafkaRecord<String, String> first = fixture.service.<String, String>startConsume("fixture", List.of(topic)).next().block(OPERATION);
            assertNotNull(first);
            fixture.awaitNoConsumers();
            assertThrows(IllegalStateException.class, () -> first.receiverOffset().commit().block(OPERATION));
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
        try (ServiceFixture fixture = new ServiceFixture(group, false); Admin admin = admin()) {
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
                assertThrows(IllegalStateException.class, stale.receiverOffset()::acknowledge);
                assertThrows(IllegalStateException.class, () -> stale.receiverOffset().commit().block(OPERATION));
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
    public void generatedProtobufMessageRoundTripsThroughTheBroker() throws Exception {
        String topic = topic(1);
        String group = "protobuf-" + UUID.randomUUID();
        Command.TestKafkaPayLoad payload = Command.TestKafkaPayLoad.newBuilder()
                .setPayload("generated payload").setPayload2("台北").build();
        try (ServiceFixture fixture = new ServiceFixture(group, false, ProtoKafkaSerializer.class, ProtoKafkaDeserializer.class);
             Admin admin = admin()) {
            CompletableFuture<KafkaRecord<String, Any>> received = fixture.service.<String, Any>startConsume("fixture", List.of(topic))
                    .doOnNext(record -> record.receiverOffset().commit().block(OPERATION)).next().toFuture();
            try {
                awaitAssignments(admin, group, 1, Set.of(new TopicPartition(topic, 0)));
                assertNotNull(fixture.service.sendMessage("fixture", topic, null, payload));
                KafkaRecord<String, Any> record = received.get(15, TimeUnit.SECONDS);
                assertNull(record.key(), "The legacy protobuf-send path accepts a null key");
                assertEquals(Any.pack(payload), record.value());
                assertEquals(payload, record.value().unpack(Command.TestKafkaPayLoad.class));
                assertEquals(1L, admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                        .get(5, TimeUnit.SECONDS).get(new TopicPartition(topic, 0)).offset());
            } finally {
                received.cancel(true);
                fixture.awaitNoConsumers();
            }
        }
    }

    @Test
    public void demandControlsDeliveryAndCancellationStopsOwnedResources() throws Exception {
        String topic = topic(1);
        String group = "demand-" + UUID.randomUUID();
        TopicPartition partition = new TopicPartition(topic, 0);
        try (ServiceFixture fixture = new ServiceFixture(group, false); Admin admin = admin()) {
            for (int index = 0; index < 140; index++) {
                send(fixture.producer, new ProducerRecord<>(topic, "key", "value-" + index));
            }
            BlockingQueue<KafkaRecord<String, String>> received = new LinkedBlockingQueue<>();
            CompletableFuture<Throwable> failure = new CompletableFuture<>();
            BaseSubscriber<KafkaRecord<String, String>> subscriber = new BaseSubscriber<>() {
                protected void hookOnSubscribe(Subscription subscription) { }
                protected void hookOnNext(KafkaRecord<String, String> record) { received.add(record); }
                protected void hookOnError(Throwable error) { failure.complete(error); }
            };
            fixture.service.<String, String>startConsume("fixture", List.of(topic)).subscribe(subscriber);
            try {
                subscriber.request(1);
                KafkaRecord<String, String> first = received.poll(15, TimeUnit.SECONDS);
                assertNotNull(first);
                assertEquals(0L, first.offset());
                fixture.awaitConsumerPaused();
                assertNull(received.poll(300, TimeUnit.MILLISECONDS), "No second delivery is permitted without demand");
                subscriber.request(1);
                KafkaRecord<String, String> second = received.poll(5, TimeUnit.SECONDS);
                assertNotNull(second);
                assertEquals(1L, second.offset());
                CompletableFuture<Void> secondCommit = second.receiverOffset().commit().toFuture();
                assertThrows(java.util.concurrent.TimeoutException.class, () -> secondCommit.get(600, TimeUnit.MILLISECONDS),
                        "A later record's commit must remain pending while offset zero is unacknowledged");
                var beforeAcknowledgment = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                        .get(5, TimeUnit.SECONDS).get(partition);
                assertTrue(beforeAcknowledgment == null || beforeAcknowledgment.offset() <= 0,
                        "A demand pause must not let Spring commit past the earlier unacknowledged record");
                first.receiverOffset().acknowledge();
                secondCommit.get(15, TimeUnit.SECONDS);
                assertEquals(2L, admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                        .get(5, TimeUnit.SECONDS).get(partition).offset());
                assertNull(received.poll(300, TimeUnit.MILLISECONDS), "Commit progress must not create extra delivery demand");
                assertFalse(failure.isDone());
            } finally {
                subscriber.cancel();
                fixture.awaitNoConsumers();
            }
        }
    }

    @Test
    public void builtInKeyedPartitioningPreservesMurmur2Affinity() throws Exception {
        String topic = topic(3);
        try (ServiceFixture fixture = new ServiceFixture("keys-" + UUID.randomUUID(), false)) {
            for (String key : List.of("alpha", "beta", "", "台北")) {
                int expected = Utils.toPositive(Utils.murmur2(key.getBytes(StandardCharsets.UTF_8))) % 3;
                for (int repeat = 0; repeat < 2; repeat++) {
                    KafkaSendResult<Integer> result = send(fixture.producer, new ProducerRecord<>(topic, key, "value"));
                    assertEquals(expected, result.recordMetadata().partition());
                    assertNull(result.exception());
                }
            }
        }
    }

    @Test
    public void configuredAutoCommitModeAcceptsExplicitConfirmedCommit() throws Exception {
        String topic = topic(1);
        String group = "auto-" + UUID.randomUUID();
        try (ServiceFixture fixture = new ServiceFixture(group, true); Admin admin = admin()) {
            send(fixture.producer, new ProducerRecord<>(topic, "key", "value"));
            KafkaRecord<String, String> record = fixture.service.<String, String>startConsume("fixture", List.of(topic))
                    .doOnNext(value -> value.receiverOffset().commit().block(OPERATION)).next().block(OPERATION);
            assertNotNull(record);
            assertEquals(1L, admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                    .get(5, TimeUnit.SECONDS).get(new TopicPartition(topic, 0)).offset());
            fixture.awaitNoConsumers();
        }
    }

    @Test
    public void jsonIntegerRoundTripsThroughTheBroker() throws Exception {
        String topic = topic(1);
        String group = "json-integer-" + UUID.randomUUID();
        TopicPartition partition = new TopicPartition(topic, 0);
        try (ServiceFixture fixture = new ServiceFixture(group, false, JsonSerializer.class, JsonDeserializer.class);
             Admin admin = admin()) {
            CompletableFuture<KafkaRecord<String, Integer>> received = fixture.service.<String, Integer>startConsume("fixture", List.of(topic))
                    .doOnNext(record -> {
                        assertNull(record.key());
                        assertInstanceOf(Integer.class, record.value());
                        assertEquals(Integer.valueOf(123), record.value());
                        record.receiverOffset().commit().block(OPERATION);
                    }).next().toFuture();
            try (AutoCloseable receiveCancellation = () -> { received.cancel(true); }) {
                awaitAssignments(admin, group, 1, Set.of(partition));
                KafkaSendResult<Integer> sent = fixture.producer.send(Mono.just(KafkaSendRecord.create(
                        new ProducerRecord<String, Object>(topic, 0, null, Integer.valueOf(123)), 71)))
                        .single().block(OPERATION);
                assertNotNull(sent);
                assertEquals(71, sent.correlationMetadata());
                assertNull(sent.exception());
                assertNotNull(sent.recordMetadata());
                assertEquals(topic, sent.recordMetadata().topic());
                assertEquals(0, sent.recordMetadata().partition());
                assertEquals(0L, sent.recordMetadata().offset());

                KafkaRecord<String, Integer> record = received.get(15, TimeUnit.SECONDS);
                assertNotNull(record);
                assertEquals(topic, record.topic());
                assertEquals(0, record.partition());
                assertEquals(sent.recordMetadata().offset(), record.offset());
                assertEquals(1L, admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                        .get(5, TimeUnit.SECONDS).get(partition).offset());
                fixture.awaitNoConsumers();
                verifyNoInteractions(fixture.log);
            }
        }
    }

    @Test
    public void invalidProtobufProducerValueReportsSerializationFailureWithoutRetryLog() throws Exception {
        String topic = topic(1);
        TopicPartition partition = new TopicPartition(topic, 0);
        try (ServiceFixture fixture = new ServiceFixture("invalid-protobuf-" + UUID.randomUUID(), false,
                ProtoKafkaSerializer.class, ProtoKafkaDeserializer.class); Admin admin = admin()) {
            List<KafkaSendResult<Integer>> results = new ArrayList<>();
            RuntimeException terminal = assertThrows(RuntimeException.class, () -> fixture.producer.send(Mono.just(
                            KafkaSendRecord.create(new ProducerRecord<String, Object>(topic, 0, null, Integer.valueOf(123)), 72)))
                    .doOnNext(results::add).blockLast(OPERATION));

            assertEquals(1, results.size());
            KafkaSendResult<Integer> result = results.get(0);
            assertEquals(72, result.correlationMetadata());
            assertNull(result.recordMetadata());
            assertSame(terminal, result.exception(), "The failed result and terminal signal must retain the same rejection");
            SerializationException serialization = assertInstanceOf(SerializationException.class, terminal);
            ClassCastException typeFailure = assertInstanceOf(ClassCastException.class, serialization.getCause());
            assertTrue(typeFailure.getMessage().contains(Integer.class.getName()));
            assertTrue(typeFailure.getMessage().contains(Any.class.getName()));
            assertEquals(0L, admin.listOffsets(Map.of(partition, OffsetSpec.latest())).all()
                    .get(5, TimeUnit.SECONDS).get(partition).offset(), "Rejected input must not append a broker record");
            verifyNoInteractions(fixture.log);
        }
    }

    private static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER.getBootstrapServers(),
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
        String topic = "xln-" + UUID.randomUUID();
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(topic, partitions, (short) 1))).all().get(10, TimeUnit.SECONDS);
            assertEquals(partitions, admin.describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS)
                    .get(topic).partitions().size());
            // Topic metadata can precede partition readiness; preserve the producer's zero-retry contract.
            Map<TopicPartition, OffsetSpec> readiness = new HashMap<>();
            for (int partition = 0; partition < partitions; partition++) {
                readiness.put(new TopicPartition(topic, partition), OffsetSpec.latest());
            }
            var offsets = admin.listOffsets(readiness).all().get(10, TimeUnit.SECONDS);
            assertEquals(readiness.keySet(), offsets.keySet());
            offsets.values().forEach(offset -> assertEquals(0L, offset.offset(), "A new partition must serve its empty log"));
        }
        return topic;
    }

    private static KafkaSendResult<Integer> send(KafkaProducer<String, Object> producer, ProducerRecord<String, Object> record) {
        KafkaSendResult<Integer> result = producer.send(Mono.just(KafkaSendRecord.create(record, 1))).blockLast(OPERATION);
        assertNotNull(result);
        assertNull(result.exception());
        return result;
    }

    private static final class ServiceFixture implements AutoCloseable {
        final ProtoLogService log = mock(ProtoLogService.class);
        final KafkaService service;
        final KafkaProducer<String, Object> producer;

        ServiceFixture(String group, boolean autoCommit) {
            this(group, autoCommit, StringSerializer.class, StringDeserializer.class);
        }

        ServiceFixture(String group, boolean autoCommit, Class<?> valueSerializer, Class<?> valueDeserializer) {
            KafkaConfig config = new KafkaConfig();
            KafkaConfig.KafkaProducerConfig producerConfig = new KafkaConfig.KafkaProducerConfig();
            producerConfig.setServerUrls(List.of(BROKER.getBootstrapServers()));
            config.setProducerConfigs(Map.of("fixture", producerConfig));
            KafkaConfig.KafkaConsumerConfig consumerConfig = new KafkaConfig.KafkaConsumerConfig();
            consumerConfig.setServerUrls(List.of(BROKER.getBootstrapServers()));
            consumerConfig.setGroupID(group);
            consumerConfig.setKeyDeserializer(StringDeserializer.class.getName());
            consumerConfig.setValueDeserializer(valueDeserializer.getName());
            consumerConfig.setAutoOffsetResetConfig("earliest");
            consumerConfig.setEnableAutoCommit(autoCommit);
            config.setConsumersConfigs(Map.of("fixture", consumerConfig));
            service = new KafkaService(config, log);
            try {
                ReflectionTestUtils.invokeMethod(service, "init");
                producer = service.createProducer("fixture", "fixture", valueSerializer);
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

        void awaitConsumerPaused() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                for (Object subscription : (java.util.Set<?>) ReflectionTestUtils.getField(service, "consumers")) {
                    org.springframework.kafka.listener.KafkaMessageListenerContainer<?, ?> container =
                            (org.springframework.kafka.listener.KafkaMessageListenerContainer<?, ?>)
                                    ReflectionTestUtils.getField(subscription, "container");
                    if (container.isContainerPaused()) {
                        return;
                    }
                }
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            fail("The consumer must observe the zero-demand pause before demand resumes");
        }

        public void close() {
            ReflectionTestUtils.invokeMethod(service, "shutdown");
            awaitNoConsumers();
            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(producer, "closed")).get());
        }
    }
}
