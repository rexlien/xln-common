package xln.common.kafka;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetCommitCallback;
import org.apache.kafka.clients.consumer.RetriableCommitFailedException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.DisconnectException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.reactivestreams.Subscription;
import org.springframework.kafka.listener.AcknowledgingConsumerAwareMessageListener;
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener;
import org.springframework.kafka.listener.ConsumerSeekAware;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import xln.common.config.KafkaConfig;
import xln.common.service.KafkaService;
import xln.common.service.ProtoLogService;

import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Timeout(10)
public class KafkaConsumerBridgeTest {
    private static final TopicPartition PARTITION = new TopicPartition("topic", 0);

    @Test
    public void acknowledgeDoesNotPretendThatBrokerCommitHasCompleted() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.subscriber.request(1);
            Acknowledgment ack = fixture.deliver(0);
            KafkaRecord<String, String> record = fixture.take();
            record.receiverOffset().acknowledge();
            verify(ack).acknowledge();
            CompletableFuture<Void> committed = record.receiverOffset().commit().toFuture();
            assertFalse(committed.isDone());
            fixture.idle();
            assertFalse(committed.isDone(), "Submitting a commit is not confirmation");
            fixture.completeCommit(null);
            committed.get(2, TimeUnit.SECONDS);
            assertEquals(1L, fixture.commits.get(0).get(PARTITION).offset());
        }
    }

    @Test
    public void aLaterCommitWaitsForAnEarlierUnacknowledgedRecord() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.subscriber.request(2);
            fixture.deliver(0);
            fixture.deliver(1);
            KafkaRecord<String, String> first = fixture.take();
            KafkaRecord<String, String> second = fixture.take();
            CompletableFuture<Void> committed = second.receiverOffset().commit().toFuture();
            fixture.idle();
            verify(fixture.consumer, never()).commitAsync(anyMap(), any(OffsetCommitCallback.class));
            first.receiverOffset().acknowledge();
            fixture.idle();
            assertEquals(2L, fixture.commits.get(0).get(PARTITION).offset());
            fixture.completeCommit(null);
            committed.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    public void commitFailureIsReportedToTheRequestingRecord() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.subscriber.request(1);
            fixture.deliver(0);
            CompletableFuture<Void> committed = fixture.take().receiverOffset().commit().toFuture();
            fixture.idle();
            IllegalStateException failure = new IllegalStateException("synthetic commit failure");
            fixture.completeCommit(failure);
            assertSame(failure, assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> committed.get(2, TimeUnit.SECONDS)).getCause());
        }
    }

    @Test
    public void retriableCommitFailureRetriesLatestContiguousOffsetWithoutEarlyConfirmation() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.subscriber.request(3);
            fixture.deliver(0);
            fixture.deliver(1);
            fixture.deliver(2);
            KafkaRecord<String, String> first = fixture.take();
            KafkaRecord<String, String> gap = fixture.take();
            KafkaRecord<String, String> later = fixture.take();
            CompletableFuture<Void> firstConfirmed = first.receiverOffset().commit().toFuture();
            fixture.idle();
            assertEquals(1L, fixture.commits.get(0).get(PARTITION).offset());
            fixture.completeCommit(new RetriableCommitFailedException(new DisconnectException()));
            assertFalse(firstConfirmed.isDone(), "A retriable transport error is neither confirmation nor final failure");

            CompletableFuture<Void> laterConfirmed = later.receiverOffset().commit().toFuture();
            fixture.idle();
            assertEquals(1L, fixture.commits.get(1).get(PARTITION).offset(),
                    "Retry must not skip the earlier unacknowledged record");
            gap.receiverOffset().acknowledge();
            fixture.idle();
            assertEquals(2, fixture.callbacks.size(), "A partition may have only one commit in flight");
            fixture.completeCommit(new RetriableCommitFailedException(new DisconnectException()));
            fixture.idle();
            assertEquals(3L, fixture.commits.get(2).get(PARTITION).offset(),
                    "Recovery must retry the latest contiguous offset rather than an obsolete target");
            assertFalse(firstConfirmed.isDone());
            assertFalse(laterConfirmed.isDone());
            fixture.completeCommit(null);
            firstConfirmed.get(2, TimeUnit.SECONDS);
            laterConfirmed.get(2, TimeUnit.SECONDS);
            assertNull(fixture.error.get(), "Transient commit recovery must retain the owning subscription");
        }
    }

    @Test
    public void revocationFencesRetriableCommitBeforeAnotherAttempt() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.subscriber.request(2);
            fixture.deliver(0);
            KafkaOffset old = fixture.take().receiverOffset();
            CompletableFuture<Void> pending = old.commit().toFuture();
            fixture.idle();
            fixture.completeCommit(new RetriableCommitFailedException(new DisconnectException()));
            assertFalse(pending.isDone());
            fixture.rebalance.onPartitionsRevokedBeforeCommit(fixture.consumer, List.of(PARTITION));
            Throwable rejection = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> pending.get(2, TimeUnit.SECONDS)).getCause();
            assertEquals("Kafka partition assignment was revoked", rejection.getMessage());
            assertThrows(IllegalStateException.class, old::acknowledge);
            fixture.idle();
            assertEquals(1, fixture.callbacks.size(), "Revoked assignments must not retry pending commits");

            fixture.rebalance.onPartitionsAssigned(fixture.consumer, List.of(PARTITION));
            fixture.deliver(0);
            CompletableFuture<Void> current = fixture.take().receiverOffset().commit().toFuture();
            fixture.idle();
            fixture.callbacks.get(0).onComplete(fixture.commits.get(0), null);
            assertFalse(current.isDone(), "An old attempt cannot confirm the replacement assignment");
            fixture.completeCommit(null);
            current.get(2, TimeUnit.SECONDS);
            assertNull(fixture.error.get());
        }
    }

    @Test
    public void retriableCommitFailureStopsAtHistoricalAttemptLimit() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.subscriber.request(2);
            fixture.deliver(0);
            CompletableFuture<Void> first = fixture.take().receiverOffset().commit().toFuture();
            RetriableCommitFailedException failure = new RetriableCommitFailedException(new DisconnectException());
            // Reactor Kafka 1.3.3 ReceiverOptions.create used 100 consecutive attempts by default.
            for (int attempt = 1; attempt < 100; attempt++) {
                fixture.idle();
                fixture.completeCommit(failure);
                assertFalse(first.isDone(), "Attempt " + attempt + " must remain eligible for retry");
            }
            fixture.idle();
            fixture.completeCommit(null);
            first.get(2, TimeUnit.SECONDS);

            fixture.deliver(1);
            CompletableFuture<Void> next = fixture.take().receiverOffset().commit().toFuture();
            for (int attempt = 1; attempt <= 100; attempt++) {
                fixture.idle();
                fixture.completeCommit(failure);
                if (attempt < 100) {
                    assertFalse(next.isDone(), "A successful confirmation must reset the consecutive failure budget");
                }
            }
            assertSame(failure, assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> next.get(2, TimeUnit.SECONDS)).getCause());
            fixture.idle();
            assertEquals(200, fixture.callbacks.size(), "Exhaustion must stop retries for the failed confirmation");
            assertNull(fixture.error.get(), "Manual commit exhaustion must report to its caller");
        }
    }

    @Test
    public void revocationFencesOldCallbacksWithoutTerminatingTheFlux() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.subscriber.request(2);
            fixture.deliver(0);
            KafkaOffset old = fixture.take().receiverOffset();
            CompletableFuture<Void> stale = old.commit().toFuture();
            fixture.idle();
            fixture.rebalance.onPartitionsRevokedBeforeCommit(fixture.consumer, List.of(PARTITION));
            assertThrows(java.util.concurrent.ExecutionException.class, () -> stale.get(2, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, old::acknowledge);
            fixture.rebalance.onPartitionsAssigned(fixture.consumer, List.of(PARTITION));
            fixture.deliver(0);
            CompletableFuture<Void> current = fixture.take().receiverOffset().commit().toFuture();
            fixture.callbacks.get(0).onComplete(fixture.commits.get(0), null);
            assertFalse(current.isDone(), "The old generation's callback cannot confirm a new record");
            fixture.idle();
            fixture.completeCommit(null);
            current.get(2, TimeUnit.SECONDS);
            assertNull(fixture.error.get());
        }
    }

    @Test
    public void cancellationFailsPendingCommitsAndStopsTheContainerOnce() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.subscriber.request(1);
            fixture.deliver(0);
            CompletableFuture<Void> committed = fixture.take().receiverOffset().commit().toFuture();
            fixture.subscriber.cancel();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> committed.get(2, TimeUnit.SECONDS));
            fixture.close();
            verify(fixture.container, times(1)).stop(any(Runnable.class));
            assertEquals(true, ((java.util.concurrent.atomic.AtomicBoolean)
                    ReflectionTestUtils.getField(fixture.bridge, "closed")).get());
            assertTrue(((reactor.core.scheduler.Scheduler) ReflectionTestUtils.getField(fixture.bridge, "scheduler")).isDisposed());
        }
    }

    @Test
    public void zeroDemandPausesAndQueueOverflowFailsInsteadOfBufferingWithoutLimit() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            fixture.deliver(0);
            assertNull(fixture.records.poll(100, TimeUnit.MILLISECONDS));
            verify(fixture.container, atLeastOnce()).pause();
            fixture.subscriber.request(1);
            assertEquals(0L, fixture.take().offset());
            assertNull(fixture.records.poll(100, TimeUnit.MILLISECONDS));
            for (int offset = 1; offset <= 257; offset++) {
                fixture.deliver(offset);
            }
            Throwable error = fixture.errors.poll(2, TimeUnit.SECONDS);
            assertNotNull(error);
            assertTrue(error.getMessage().contains("bounded"));
            assertTrue(((java.util.Queue<?>) ReflectionTestUtils.getField(fixture.bridge, "queue")).isEmpty());
        }
    }

    @Test
    public void blockingCommitOnDownstreamWorkerProgressesThroughIdleConsumerCallback() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            CompletableFuture<Void> processed = new CompletableFuture<>();
            fixture.onRecord.set(record -> {
                try {
                    record.receiverOffset().commit().block(Duration.ofSeconds(2));
                    processed.complete(null);
                } catch (Throwable failure) {
                    processed.completeExceptionally(failure);
                }
            });
            fixture.subscriber.request(1);
            fixture.deliver(0);
            fixture.take();
            fixture.awaitPendingCommit();
            fixture.idle();
            fixture.completeCommit(null);
            processed.get(2, TimeUnit.SECONDS);
            assertNotSame(Thread.currentThread(), fixture.deliveryThread.get());
        }
    }

    @Test
    public void configuredAutoCommitModeStillConfirmsExplicitNativeCommit() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            fixture.subscriber.request(1);
            fixture.deliver(0);
            CompletableFuture<Void> committed = fixture.take().receiverOffset().commit().toFuture();
            assertFalse(committed.isDone());
            fixture.idle();
            fixture.completeCommit(null);
            committed.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    public void shutdownCompletesActiveSafeStreamAndPreventsLateResubscription() throws Exception {
        RetryProbe service = new RetryProbe(false);
        Flux<KafkaRecord<String, String>> safe = service.startSafeConsume("fixture", List.of("topic"),
                record -> { }, Duration.ofSeconds(1));
        CompletableFuture<Void> completion = safe.then().toFuture();
        try {
            assertEquals(1, service.subscriptions.get());
            ReflectionTestUtils.invokeMethod(service, "shutdown");
            completion.get(2, TimeUnit.SECONDS);
            assertEquals(1, service.cancellations.get());
            safe.then().toFuture().get(2, TimeUnit.SECONDS);
            assertEquals(1, service.subscriptions.get(), "A stopped service must not subscribe to the source again");
        } finally {
            completion.cancel(true);
            ReflectionTestUtils.invokeMethod(service, "shutdown");
        }
    }

    @Test
    public void shutdownCancelsPendingSafeRetryWithoutResubscribing() throws Exception {
        RetryProbe service = new RetryProbe(true);
        CompletableFuture<Void> completion = service.<String, String>startSafeConsume("fixture", List.of("topic"),
                record -> { }, Duration.ofSeconds(1)).then().toFuture();
        try {
            assertTrue(service.firstFailure.await(2, TimeUnit.SECONDS), "The first source failure must schedule its retry");
            assertEquals(1, service.subscriptions.get());
            ReflectionTestUtils.invokeMethod(service, "shutdown");
            completion.get(2, TimeUnit.SECONDS);
            assertFalse(service.resubscription.await(1500, TimeUnit.MILLISECONDS),
                    "Shutdown must cancel the pending one-second backoff rather than resubscribing");
            assertEquals(1, service.subscriptions.get());
        } finally {
            completion.cancel(true);
            ReflectionTestUtils.invokeMethod(service, "shutdown");
        }
    }

    private static final class RetryProbe extends KafkaService {
        final AtomicInteger subscriptions = new AtomicInteger();
        final AtomicInteger cancellations = new AtomicInteger();
        final CountDownLatch firstFailure = new CountDownLatch(1);
        final CountDownLatch resubscription = new CountDownLatch(1);
        private final boolean failImmediately;

        RetryProbe(boolean failImmediately) {
            super(new KafkaConfig(), mock(ProtoLogService.class));
            this.failImmediately = failImmediately;
        }

        @Override
        public <K, V> Flux<KafkaRecord<K, V>> startConsume(String consumerName, java.util.Collection<String> topics) {
            return Flux.defer(() -> {
                if (subscriptions.incrementAndGet() > 1) {
                    resubscription.countDown();
                }
                if (failImmediately) {
                    return Flux.<KafkaRecord<K, V>>error(new IllegalStateException("deterministic retry fixture"))
                            .doFinally(signal -> firstFailure.countDown());
                }
                return Flux.<KafkaRecord<K, V>>never().doOnCancel(cancellations::incrementAndGet);
            });
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Consumer<String, String> consumer = mock(Consumer.class);
        final KafkaMessageListenerContainer<String, String> container = mock(KafkaMessageListenerContainer.class);
        final BlockingQueue<KafkaRecord<String, String>> records = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicReference<Thread> deliveryThread = new AtomicReference<>();
        final AtomicReference<java.util.function.Consumer<KafkaRecord<String, String>>> onRecord = new AtomicReference<>(record -> { });
        final List<Map<TopicPartition, OffsetAndMetadata>> commits = new ArrayList<>();
        final List<OffsetCommitCallback> callbacks = new ArrayList<>();
        final Object bridge;
        final AcknowledgingConsumerAwareMessageListener<String, String> listener;
        final ConsumerAwareRebalanceListener rebalance;
        final BaseSubscriber<KafkaRecord<String, String>> subscriber = new BaseSubscriber<>() {
            protected void hookOnSubscribe(Subscription subscription) { }
            protected void hookOnNext(KafkaRecord<String, String> record) {
                deliveryThread.set(Thread.currentThread());
                records.add(record);
                onRecord.get().accept(record);
            }
            protected void hookOnError(Throwable failure) { error.set(failure); errors.add(failure); }
        };

        Fixture(boolean autoCommit) throws Exception {
            AtomicReference<FluxSink<KafkaRecord<String, String>>> sink = new AtomicReference<>();
            Flux.<KafkaRecord<String, String>>create(sink::set, FluxSink.OverflowStrategy.ERROR).subscribe(subscriber);
            Constructor<?> constructor = Class.forName("xln.common.service.KafkaService$ConsumerSubscription")
                    .getDeclaredConstructor(FluxSink.class, KafkaMessageListenerContainer.class, boolean.class, Runnable.class);
            constructor.setAccessible(true);
            bridge = constructor.newInstance(sink.get(), container, autoCommit, (Runnable) () -> { });
            listener = (AcknowledgingConsumerAwareMessageListener<String, String>) bridge;
            rebalance = (ConsumerAwareRebalanceListener) bridge;
            doAnswer(invocation -> {
                commits.add(invocation.getArgument(0));
                callbacks.add(invocation.getArgument(1));
                return null;
            }).when(consumer).commitAsync(anyMap(), any(OffsetCommitCallback.class));
            doAnswer(invocation -> { ((Runnable) invocation.getArgument(0)).run(); return null; })
                    .when(container).stop(any(Runnable.class));
            rebalance.onPartitionsAssigned(consumer, List.of(PARTITION));
        }

        Acknowledgment deliver(long offset) {
            Acknowledgment ack = mock(Acknowledgment.class);
            listener.onMessage(new ConsumerRecord<>("topic", 0, offset, "key", "value-" + offset), ack, consumer);
            return ack;
        }

        KafkaRecord<String, String> take() throws InterruptedException {
            KafkaRecord<String, String> record = records.poll(2, TimeUnit.SECONDS);
            assertNotNull(record, "A demanded record must be delivered before the deadline");
            return record;
        }

        void idle() { ((ConsumerSeekAware) bridge).onIdleContainer(Map.of(PARTITION, 0L), null); }

        void awaitPendingCommit() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                synchronized (bridge) {
                    if ((Integer) ReflectionTestUtils.getField(bridge, "pendingCommitCount") > 0) {
                        return;
                    }
                }
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            fail("Downstream must register its explicit commit before the consumer idle callback is driven");
        }

        void completeCommit(Exception failure) {
            assertFalse(callbacks.isEmpty(), "The owning thread must submit a native commit");
            int index = callbacks.size() - 1;
            callbacks.get(index).onComplete(commits.get(index), failure);
        }

        public void close() { ReflectionTestUtils.invokeMethod(bridge, "close"); }
    }
}
