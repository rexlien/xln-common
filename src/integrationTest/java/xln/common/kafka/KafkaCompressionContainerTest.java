package xln.common.kafka;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.Metric;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 90, unit = TimeUnit.SECONDS)
public class KafkaCompressionContainerTest {
    private static final Duration OPERATION = Duration.ofSeconds(15);
    private static final int RECORD_COUNT = 96;
    private static final KafkaContainer BROKER = new KafkaContainer(DockerImageName.parse(
            "apache/kafka@sha256:1213eb3943d551e5ed1fca7a4e109001cee35770b66a02a0c37a8964efe09b69"))
            .withReuse(false).withStartupTimeout(Duration.ofSeconds(60));

    @BeforeAll
    static void startBrokerAndProveReadiness() throws Exception {
        Path clientJar = Path.of(KafkaConsumer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (var jar = new JarFile(clientJar.toFile())) {
            var metadata = jar.getJarEntry("kafka/kafka-version.properties");
            assertNotNull(metadata, "The loaded Kafka client JAR must publish its version");
            var version = new Properties();
            try (var input = jar.getInputStream(metadata)) {
                version.load(input);
            }
            assertEquals("4.4.0", version.getProperty("version"), "Qualify the approved native Kafka client");
        }
        try {
            BROKER.start();
            Admin admin = admin();
            try {
                assertFalse(admin.describeCluster().nodes().get(10, TimeUnit.SECONDS).isEmpty(),
                        "The isolated broker must answer Kafka Admin requests before codec qualification");
            } finally {
                admin.close(OPERATION);
            }
        } catch (Exception | Error failure) {
            try {
                BROKER.stop();
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    @AfterAll
    static void stopBroker() {
        BROKER.stop();
        assertFalse(BROKER.isRunning(), "The owned Kafka container must stop after codec qualification");
    }

    @Test
    public void lz4RoundTripsCompressedRecords() throws Exception {
        roundTripCompressedRecords("lz4");
    }

    @Test
    public void snappyRoundTripsCompressedRecords() throws Exception {
        roundTripCompressedRecords("snappy");
    }

    @Test
    public void zstdRoundTripsCompressedRecords() throws Exception {
        roundTripCompressedRecords("zstd");
    }

    private static void roundTripCompressedRecords(String codec) throws Exception {
        String topic = "compression-" + codec + "-" + UUID.randomUUID();
        TopicPartition partition = new TopicPartition(topic, 0);
        Admin admin = admin();
        try {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
                            .configs(Map.of(TopicConfig.COMPRESSION_TYPE_CONFIG, "producer"))))
                    .all().get(10, TimeUnit.SECONDS);
            ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
            assertEquals("producer", admin.describeConfigs(List.of(resource)).all().get(10, TimeUnit.SECONDS)
                    .get(resource).get(TopicConfig.COMPRESSION_TYPE_CONFIG).value(),
                    "The broker must retain producer compression instead of overriding it");
        } finally {
            admin.close(OPERATION);
        }

        List<byte[]> keys = new ArrayList<>();
        List<byte[]> values = new ArrayList<>();
        for (int index = 0; index < RECORD_COUNT; index++) {
            keys.add(("key-台北-🙂-" + index).getBytes(StandardCharsets.UTF_8));
            byte[] text = ("payload-" + index + "-台北-日本語-🙂-\n" + "compressible-data-".repeat(512))
                    .getBytes(StandardCharsets.UTF_8);
            byte[] value = new byte[text.length + 256];
            System.arraycopy(text, 0, value, 0, text.length);
            for (int binary = 0; binary < 256; binary++) {
                value[text.length + binary] = (byte) (binary + index);
            }
            values.add(value);
        }

        Map<String, Object> producerProperties = Map.ofEntries(
                Map.entry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER.getBootstrapServers()),
                Map.entry(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class),
                Map.entry(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class),
                Map.entry(ProducerConfig.COMPRESSION_TYPE_CONFIG, codec),
                Map.entry(ProducerConfig.BATCH_SIZE_CONFIG, 262144),
                Map.entry(ProducerConfig.LINGER_MS_CONFIG, 100),
                Map.entry(ProducerConfig.ACKS_CONFIG, "all"),
                Map.entry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true),
                Map.entry(ProducerConfig.MAX_BLOCK_MS_CONFIG, 10000L),
                Map.entry(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000),
                Map.entry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 15000));
        assertEquals(codec, new ProducerConfig(producerProperties).getString(ProducerConfig.COMPRESSION_TYPE_CONFIG),
                "Pass the selected effective codec directly to the native producer");
        org.apache.kafka.clients.producer.KafkaProducer<byte[], byte[]> producer =
                new org.apache.kafka.clients.producer.KafkaProducer<>(producerProperties);
        try {
            List<Future<RecordMetadata>> sends = new ArrayList<>();
            long deadline = System.nanoTime() + OPERATION.toNanos();
            for (int index = 0; index < RECORD_COUNT; index++) {
                sends.add(producer.send(new ProducerRecord<>(topic, 0, keys.get(index), values.get(index))));
            }
            for (int index = 0; index < RECORD_COUNT; index++) {
                RecordMetadata sent = sends.get(index).get(remaining(deadline).toNanos(), TimeUnit.NANOSECONDS);
                assertEquals(topic, sent.topic());
                assertEquals(0, sent.partition());
                assertEquals(index, sent.offset(), "Compressed batches must preserve producer order");
            }
            Metric compression = producer.metrics().entrySet().stream()
                    .filter(entry -> entry.getKey().group().equals("producer-metrics")
                            && entry.getKey().name().equals("compression-rate-avg"))
                    .map(Map.Entry::getValue).findFirst().orElseThrow();
            double ratio = assertInstanceOf(Number.class, compression.metricValue()).doubleValue();
            assertTrue(ratio > 0 && ratio < 1,
                    () -> codec + " must actually compress the batched payloads; observed ratio=" + ratio);
        } finally {
            producer.close(OPERATION);
        }

        KafkaConsumer<byte[], byte[]> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "compression-reader-" + UUID.randomUUID(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10000,
                ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000));
        try {
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            int received = 0;
            long deadline = System.nanoTime() + OPERATION.toNanos();
            while (received < RECORD_COUNT) {
                Duration available = remaining(deadline);
                for (var record : consumer.poll(available.compareTo(Duration.ofSeconds(1)) > 0
                        ? Duration.ofSeconds(1) : available)) {
                    assertTrue(received < RECORD_COUNT, "The isolated topic must not contain extra records");
                    assertEquals(topic, record.topic());
                    assertEquals(0, record.partition());
                    assertEquals(received, record.offset(), "Decompression must preserve every offset and order");
                    assertArrayEquals(keys.get(received), record.key(), "The binary key must survive " + codec);
                    assertArrayEquals(values.get(received), record.value(), "Unicode and binary payload must survive " + codec);
                    received++;
                }
            }
            assertEquals(RECORD_COUNT, received);
            assertEquals((long) RECORD_COUNT, consumer.position(partition, OPERATION));
            assertEquals((long) RECORD_COUNT, consumer.endOffsets(List.of(partition), OPERATION).get(partition));
        } finally {
            consumer.close(OPERATION);
        }
    }

    private static Duration remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        assertTrue(nanos > 0, "Kafka codec operations must finish before their deadline");
        return Duration.ofNanos(nanos);
    }

    private static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER.getBootstrapServers(),
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000, AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10000));
    }
}
