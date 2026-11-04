package xln.common.kafka;

import com.google.protobuf.Any;
import com.google.protobuf.StringValue;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import xln.common.config.KafkaConfig;
import xln.common.proto.command.Command;
import xln.common.service.KafkaService;
import xln.common.service.ProtoLogService;

import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Timeout(10)
public class KafkaProducerContractTest {
    private static final Duration DEADLINE = Duration.ofSeconds(3);

    @Test
    public void nativeSuccessPreservesCorrelationMetadataAndPublisherOrder() throws Exception {
        KafkaTemplate<String, Object> template = mock(KafkaTemplate.class);
        DefaultKafkaProducerFactory<String, Object> factory = mock(DefaultKafkaProducerFactory.class);
        CompletableFuture<SendResult<String, Object>> first = new CompletableFuture<>();
        RecordMetadata metadata = metadata(4);
        when(template.send(any(ProducerRecord.class))).thenReturn(first,
                CompletableFuture.completedFuture(new SendResult<>(new ProducerRecord<>("topic", "key", "second"), metadata)));
        try (KafkaProducer<String, Object> producer = handle(template, factory)) {
            CompletableFuture<List<KafkaSendResult<Integer>>> results = producer.send(Flux.just(
                    KafkaSendRecord.create(new ProducerRecord<>("topic", "key", "first"), 11),
                    KafkaSendRecord.create(new ProducerRecord<>("topic", "key", "second"), 12))).collectList().toFuture();
            verify(template, times(1)).send(any(ProducerRecord.class));
            first.complete(new SendResult<>(new ProducerRecord<>("topic", "key", "first"), metadata));
            List<KafkaSendResult<Integer>> actual = results.get(3, TimeUnit.SECONDS);
            assertEquals(List.of(11, 12), actual.stream().map(KafkaSendResult::correlationMetadata).toList());
            assertSame(metadata, actual.get(0).recordMetadata());
            assertNull(actual.get(0).exception());
        }
        verify(factory).destroy();
    }

    @Test
    public void failureEmitsCorrelatedResultThenSignalsOriginalFailure() throws Exception {
        KafkaTemplate<String, Object> template = mock(KafkaTemplate.class);
        RuntimeException failure = new IllegalStateException("synthetic send failure");
        when(template.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.failedFuture(failure));
        try (KafkaProducer<String, Object> producer = handle(template, mock(DefaultKafkaProducerFactory.class))) {
            java.util.ArrayList<KafkaSendResult<Integer>> results = new java.util.ArrayList<>();
            RuntimeException actual = assertThrows(RuntimeException.class, () -> producer.send(Mono.just(
                    KafkaSendRecord.create(new ProducerRecord<>("topic", "key", "value"), 71)))
                    .doOnNext(results::add).blockLast(DEADLINE));
            assertSame(failure, actual);
            assertEquals(1, results.size());
            assertEquals(71, results.get(0).correlationMetadata());
            assertSame(failure, results.get(0).exception());
            assertNull(results.get(0).recordMetadata());
        }
    }

    @Test
    public void ignoredSendInitiatesOnceAndAdditionalSubscribersNeverResend() throws Exception {
        KafkaService service = service(mock(ProtoLogService.class));
        KafkaProducer<String, Object> producer = mock(KafkaProducer.class);
        AtomicInteger sends = new AtomicInteger();
        CountDownLatch initiated = new CountDownLatch(1);
        CountDownLatch terminated = new CountDownLatch(1);
        CompletableFuture<KafkaSendResult<Integer>> completion = new CompletableFuture<>();
        when(producer.send(any())).thenAnswer(invocation -> Flux.defer(() -> {
            sends.incrementAndGet();
            initiated.countDown();
            return Mono.fromFuture(completion).doFinally(signal -> terminated.countDown());
        }));
        producers(service).put("fixture", producer);
        try {
            var result = service.sendObject("fixture", "topic", "key", "value");
            assertTrue(initiated.await(3, TimeUnit.SECONDS), "Ignoring the result must still initiate sending");
            var first = result.next().toFuture();
            var second = result.next().toFuture();
            completion.complete(outcome(31));
            assertEquals(31, first.get(3, TimeUnit.SECONDS).correlationMetadata());
            assertEquals(31, second.get(3, TimeUnit.SECONDS).correlationMetadata());
            assertEquals(1, sends.get());
            assertTrue(terminated.await(3, TimeUnit.SECONDS));
            var late = result.next().toFuture();
            try {
                assertFalse(late.isDone(), "The existing hot result waits for another connection after termination");
                assertEquals(1, sends.get(), "A late result subscription must not initiate a new send");
            } finally {
                late.cancel(true);
            }
        } finally {
            ReflectionTestUtils.invokeMethod(service, "shutdown");
        }
    }

    @Test
    public void protobufFailureWritesTheExactRetryEnvelopeOnce() throws Exception {
        ProtoLogService log = mock(ProtoLogService.class);
        KafkaService service = service(log);
        KafkaProducer<String, Object> producer = mock(KafkaProducer.class);
        when(producer.send(any())).thenReturn(Flux.error(new IllegalStateException("synthetic failure")));
        producers(service).put("fixture", producer);
        StringValue payload = StringValue.of("payload");
        try {
            service.sendMessage("fixture", "topic", "key", payload);
            org.mockito.ArgumentCaptor<Any> envelope = org.mockito.ArgumentCaptor.forClass(Any.class);
            verify(log, timeout(3000).times(1)).log(envelope.capture());
            Command.Retry retry = envelope.getValue().unpack(Command.Retry.class);
            assertEquals("kafka://fixture", retry.getPath());
            Command.KafkaMessage message = retry.getObj().unpack(Command.KafkaMessage.class);
            assertEquals("topic", message.getTopic());
            assertEquals(StringValue.of("key"), message.getKey());
            assertEquals(Any.pack(payload), message.getPayload());
        } finally {
            ReflectionTestUtils.invokeMethod(service, "shutdown");
        }
    }

    @Test
    public void mappedDefaultsAndAllNamedUnnamedAndReplacedHandlesAreOwnedUntilShutdown() {
        KafkaConfig config = new KafkaConfig();
        KafkaConfig.KafkaProducerConfig settings = new KafkaConfig.KafkaProducerConfig();
        settings.setServerUrls(List.of("127.0.0.1:1"));
        config.setProducerConfigs(Map.of("settings", settings));
        KafkaService service = new KafkaService(config, mock(ProtoLogService.class));
        ReflectionTestUtils.invokeMethod(service, "init");
        KafkaProducer<?, ?> unnamed = service.createProducer("settings", StringSerializer.class, StringSerializer.class);
        KafkaProducer<?, ?> replaced = service.createProducer("named", "settings", StringSerializer.class);
        KafkaProducer<?, ?> current = service.createProducer("named", "settings", StringSerializer.class);
        assertSame(current, service.getProducer("named"));
        Map<String, Map<String, Object>> properties = (Map<String, Map<String, Object>>) ReflectionTestUtils.getField(service, "producerProps");
        assertFalse(properties.get("settings").containsKey(ProducerConfig.PARTITIONER_CLASS_CONFIG));
        assertEquals(false, properties.get("settings").get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG));
        assertEquals("1", properties.get("settings").get(ProducerConfig.ACKS_CONFIG));
        ReflectionTestUtils.invokeMethod(service, "shutdown");
        ReflectionTestUtils.invokeMethod(service, "shutdown");
        for (KafkaProducer<?, ?> producer : List.of(unnamed, replaced, current)) {
            assertEquals(true, ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(producer, "closed")).get());
            assertThrows(IllegalStateException.class, () -> producer.send(Flux.empty()).blockLast(DEADLINE));
        }
    }

    @Test
    public void closingAHandleTwiceDestroysItsTemplateAndFactoryOnce() throws Exception {
        KafkaTemplate<String, Object> template = mock(KafkaTemplate.class);
        DefaultKafkaProducerFactory<String, Object> factory = mock(DefaultKafkaProducerFactory.class);
        KafkaProducer<String, Object> producer = handle(template, factory);
        producer.close();
        producer.close();
        verify(template).destroy();
        verify(factory).destroy();
    }

    private static KafkaService service(ProtoLogService log) {
        KafkaService service = new KafkaService(new KafkaConfig(), log);
        ReflectionTestUtils.invokeMethod(service, "init");
        return service;
    }

    private static Map<String, KafkaProducer<String, Object>> producers(KafkaService service) {
        return (Map<String, KafkaProducer<String, Object>>) ReflectionTestUtils.getField(service, "kafkaSenders");
    }

    private static KafkaProducer<String, Object> handle(KafkaTemplate<String, Object> template,
                                                       DefaultKafkaProducerFactory<String, Object> factory) throws Exception {
        Constructor<?> constructor = Class.forName("xln.common.service.KafkaService$ProducerHandle")
                .getDeclaredConstructor(KafkaTemplate.class, DefaultKafkaProducerFactory.class);
        constructor.setAccessible(true);
        return (KafkaProducer<String, Object>) constructor.newInstance(template, factory);
    }

    private static RecordMetadata metadata(long offset) {
        return new RecordMetadata(new TopicPartition("topic", 1), offset, 0, 1L, 3, 5);
    }

    private static KafkaSendResult<Integer> outcome(int correlation) {
        return new KafkaSendResult<>() {
            public RecordMetadata recordMetadata() { return metadata(0); }
            public Exception exception() { return null; }
            public Integer correlationMetadata() { return correlation; }
        };
    }
}
