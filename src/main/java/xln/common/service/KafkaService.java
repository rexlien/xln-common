package xln.common.service;

import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.StringValue;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.RangeAssignor;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.errors.RetriableException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.event.ConsumerStoppedEvent;
import org.springframework.kafka.listener.AcknowledgingConsumerAwareMessageListener;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener;
import org.springframework.kafka.listener.ConsumerSeekAware;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.ConnectableFlux;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import org.reactivestreams.Publisher;
import reactor.util.retry.Retry;
import xln.common.kafka.KafkaProducer;
import xln.common.kafka.KafkaSendRecord;
import xln.common.kafka.KafkaSendResult;
import xln.common.kafka.KafkaRecord;
import xln.common.kafka.KafkaOffset;
import reactor.core.scheduler.Schedulers;
import xln.common.config.KafkaConfig;
import xln.common.proto.command.Command;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;


@Service
@Slf4j
public class KafkaService {

    private final Map<String, KafkaConfig.KafkaProducerConfig> producerConfigs;
    private final Map<String, KafkaConfig.KafkaConsumerConfig> consumerConfigs;

    private final ConcurrentHashMap<String, Map<String, Object>> producerProps = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Map<String, Object>> consumerProps = new ConcurrentHashMap<>();


    private final ConcurrentHashMap<String, KafkaProducer<String, Object>> kafkaSenders = new ConcurrentHashMap<>();
    private static final int MAX_POLL_RECORDS = 128;
    // Preserve ReceiverOptions.create's Reactor Kafka 1.3.3 default for manual commit recovery.
    private static final int MAX_COMMIT_ATTEMPTS = 100;
    private final Object lifecycle = new Object();
    private final Set<KafkaProducer<?, ?>> producers = ConcurrentHashMap.newKeySet();
    private final Set<ConsumerSubscription<?, ?>> consumers = ConcurrentHashMap.newKeySet();
    private final Set<Disposable> sends = ConcurrentHashMap.newKeySet();
    private final Sinks.Empty<Void> shutdownSignal = Sinks.empty();
    private boolean closed;
    private final AtomicInteger consumerID = new AtomicInteger(0);
    private final AtomicInteger correlationID = new AtomicInteger(0);

    private final ProtoLogService protoLogService;
    private final KafkaConfig kafkaConfig;

    public KafkaService(KafkaConfig kafkaConfig, ProtoLogService protoLogService) {

        this.protoLogService = protoLogService;
        this.kafkaConfig = kafkaConfig;
        producerConfigs = kafkaConfig.getProducerConfigs();
        consumerConfigs = kafkaConfig.getConsumersConfigs();

    }

    @PostConstruct
    private void init() {

        if (producerConfigs != null) {
            for (Map.Entry<String, KafkaConfig.KafkaProducerConfig> kv : producerConfigs.entrySet()) {

                StringBuilder builder = new StringBuilder();
                boolean firstIter = true;
                for (String url : kv.getValue().getServerUrls()) {

                    if (firstIter) {
                        firstIter = false;
                    } else {
                        builder.append(",");
                    }
                    builder.append(url);
                }

                Map<String, Object> props = new HashMap<>();
                props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, builder.toString());

                props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, kv.getValue().getRequestTimeout());
                props.put(ProducerConfig.ACKS_CONFIG, kv.getValue().getAcks());
                props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, kv.getValue().getMaxBlockTime());
                props.put(ProducerConfig.RETRIES_CONFIG, kv.getValue().getRetryCount());
                // Preserve delivery settings; supported built-in partitioning retains keyed murmur2 affinity.
                props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, false);
                props.put("enable.metrics.push", false);
                props.put("retry.backoff.max.ms", 100);

                var security = kv.getValue().getSecurity();
                if(security != null) {
                    props.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, security.getProtocol());
                    props.put(SaslConfigs.SASL_MECHANISM, security.getMechanism());

                    props.put(SaslConfigs.SASL_JAAS_CONFIG, security.getJaasModule() + " required username=\"" + security.getUserName() + "\" password=\"" + security.getPassword() + "\";");
                }

                producerProps.put(kv.getKey(), props);
            }
        }


        for (Map.Entry<String, KafkaConfig.KafkaConsumerConfig> kv : consumerConfigs.entrySet()) {

            StringBuilder builder = new StringBuilder();
            boolean firstIter = true;
            for (String url : kv.getValue().getServerUrls()) {

                if (firstIter) {
                    firstIter = false;
                } else {
                    builder.append(",");
                }
                builder.append(url);
            }

            Map<String, Object> props = new HashMap<>();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, builder.toString());
            props.put(ConsumerConfig.GROUP_ID_CONFIG, kv.getValue().getGroupID());
            props.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 10000);
            props.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, Collections.singletonList(RangeAssignor.class));
            props.put("enable.metrics.push", false);
            props.put("retry.backoff.max.ms", 100);
            props.put(ConsumerConfig.GROUP_PROTOCOL_CONFIG, "classic");
            props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, MAX_POLL_RECORDS);
            props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, kv.getValue().isEnableAutoCommit());

            try {
                props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, Class.forName(kv.getValue().getKeyDeserializer()));
                props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, Class.forName(kv.getValue().getValueDeserializer()));
                props.put(JsonDeserializer.TRUSTED_PACKAGES, "*");
            } catch (ClassNotFoundException ex) {
                log.error(ex.toString());
            }
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, kv.getValue().getAutoOffsetResetConfig());
            if (kv.getValue().isEnableAutoCommit()) {
                props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, kv.getValue().isEnableAutoCommit());
                props.put(ConsumerConfig.AUTO_COMMIT_INTERVAL_MS_CONFIG, kv.getValue().getAutoCommitInterval());
            }
            consumerProps.put(kv.getKey(), props);

        }
        for(var kv : kafkaConfig.getProducers().entrySet()) {
            try {
                this.createProducer(kv.getKey(), kv.getValue().getConfigName(), Class.forName(kv.getValue().getValueDeserializer()));

            }catch (ClassNotFoundException ex) {
                log.error("", ex);
            }
        }

    }

    public <K, V, T, U> KafkaProducer<K, V> createProducer(String producerConfig, Class<T> kClass, Class<U> vClass) {
        synchronized (lifecycle) {
            if (closed) {
                throw new IllegalStateException("Kafka service is closed");
            }
            Map<String, Object> configured = producerProps.get(producerConfig);
            if (configured == null) {
                return null;
            }
            Map<String, Object> properties = new HashMap<>(configured);
            properties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, kClass);
            properties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, vClass);
            DefaultKafkaProducerFactory<K, V> factory = new DefaultKafkaProducerFactory<>(properties);
            ProducerHandle<K, V> producer = new ProducerHandle<>(new KafkaTemplate<>(factory), factory);
            producers.add(producer);
            return producer;
        }
    }

    public <T> KafkaProducer<String, Object> createProducer(String name, String producerConfig, Class<T> valueSerializer) {
        synchronized (lifecycle) {
            KafkaProducer<String, Object> producer = createProducer(producerConfig, StringSerializer.class, valueSerializer);
            if (producer != null) {
                // Previously returned handles remain usable until explicitly closed or service shutdown.
                kafkaSenders.put(name, producer);
            }
            return producer;
        }
    }

    public KafkaProducer<String, Object> getProducer(String name) {
        return kafkaSenders.get(name);
    }

    public <K, V> Flux<KafkaRecord<K, V>> startConsume(String consumerName, Collection<String> topic) {
        Map<String, Object> configured = consumerProps.get(consumerName);
        HashMap<String, Object> properties = new HashMap<>(Objects.requireNonNull(configured, "Unknown Kafka consumer"));
        try {
            properties.put(ConsumerConfig.CLIENT_ID_CONFIG, InetAddress.getLocalHost().getHostName() + "-" + consumerID.getAndIncrement());
        } catch (UnknownHostException ex) {
            log.error("", ex);
            return null;
        }
        String[] topics = topic.toArray(new String[0]);
        return Flux.create(sink -> {
            ConsumerSubscription<K, V> subscription;
            synchronized (lifecycle) {
                if (closed) {
                    sink.error(new IllegalStateException("Kafka service is closed"));
                    return;
                }
                boolean autoCommit = Boolean.TRUE.equals(properties.get(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG));
                ContainerProperties containerProperties = new ContainerProperties(topics);
                containerProperties.setAckMode(autoCommit ? ContainerProperties.AckMode.BATCH : ContainerProperties.AckMode.MANUAL);
                containerProperties.setAsyncAcks(!autoCommit);
                containerProperties.setSyncCommits(false);
                // Complete the poll before pausing so async acknowledgment gaps survive demand pauses.
                containerProperties.setPauseImmediate(false);
                containerProperties.setPollTimeout(100);
                containerProperties.setIdleEventInterval(100L);
                containerProperties.setShutdownTimeout(10000);
                KafkaMessageListenerContainer<K, V> container = new KafkaMessageListenerContainer<>(
                        new DefaultKafkaConsumerFactory<>(properties), containerProperties);
                AtomicReference<ConsumerSubscription<K, V>> reference = new AtomicReference<>();
                subscription = new ConsumerSubscription<>(sink, container, autoCommit, () -> {
                    ConsumerSubscription<K, V> owned = reference.get();
                    if (owned != null) {
                        consumers.remove(owned);
                    }
                });
                reference.set(subscription);
                container.getContainerProperties().setMessageListener(subscription);
                container.getContainerProperties().setConsumerRebalanceListener(subscription);
                ConsumerSubscription<K, V> owner = subscription;
                container.setCommonErrorHandler(new CommonErrorHandler() {
                    @Override
                    public boolean isAckAfterHandle() {
                        return false;
                    }

                    @Override
                    public void handleOtherException(Exception failure, org.apache.kafka.clients.consumer.Consumer<?, ?> consumer,
                                                     MessageListenerContainer listenerContainer, boolean batchListener) {
                        owner.fail(failure);
                    }

                    @Override
                    public boolean handleOne(Exception failure, ConsumerRecord<?, ?> record,
                                             org.apache.kafka.clients.consumer.Consumer<?, ?> consumer,
                                             MessageListenerContainer listenerContainer) {
                        owner.fail(failure);
                        return false;
                    }
                });
                container.setApplicationEventPublisher(event -> {
                    if (event instanceof ConsumerStoppedEvent) {
                        owner.fail(new IllegalStateException("Kafka consumer stopped: " + ((ConsumerStoppedEvent) event).getReason()));
                    }
                });
                consumers.add(subscription);
                if (subscription.closed.get()) {
                    consumers.remove(subscription);
                }
            }
            subscription.start();
        }, FluxSink.OverflowStrategy.ERROR);
    }

    public <K, V> Flux<KafkaRecord<K, V>> startSafeConsume(String consumerName, Collection<String> topic,
                                                          Consumer<KafkaRecord<K, V>> processor, Duration maxBackoff) {
        return this.<K, V>startConsume(consumerName, topic)
                .map(record -> {
                    try {
                        processor.accept(record);
                        return record;
                    } catch (Exception failure) {
                        log.error("Kafka retry consume exception:", failure);
                        throw failure;
                    }
                })
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(maxBackoff))
                .takeUntilOther(shutdownSignal.asMono());
    }

    public ConnectableFlux<KafkaSendResult<Integer>> sendObject(String name, String topic, String key, Object object) {
        KafkaProducer<String, Object> producer = getProducer(name);
        if (producer == null) {
            return null;
        }
        KafkaSendRecord<String, Object, Integer> record = KafkaSendRecord.create(
                new ProducerRecord<>(topic, key, object), correlationID.getAndIncrement());
        return connectSend(producer.send(Mono.just(record)).doOnError(failure -> log.error("Exception", failure)));
    }

    public ConnectableFlux<KafkaSendResult<Integer>> sendMessage(String name, String topic, String key, Message message) {
        KafkaProducer<String, Object> producer = getProducer(name);
        if (producer == null) {
            log.warn("producer not found");
            return null;
        }
        KafkaSendRecord<String, Object, Integer> record = KafkaSendRecord.create(
                new ProducerRecord<>(topic, key, Any.pack(message)), correlationID.getAndIncrement());
        return connectSend(producer.send(Mono.just(record)).doOnError(failure -> {
            log.error("Exception", failure);
            Command.KafkaMessage.Builder kafkaMessage = Command.KafkaMessage.newBuilder()
                    .setTopic(topic).setPayload(Any.pack(message));
            if (key != null) {
                kafkaMessage.setKey(StringValue.of(key));
            }
            Command.Retry retryCommand = Command.Retry.newBuilder().setPath("kafka://" + name)
                    .setObj(Any.pack(kafkaMessage.build())).build();
            protoLogService.log(Any.pack(retryCommand));
        }));
    }

    private ConnectableFlux<KafkaSendResult<Integer>> connectSend(Flux<KafkaSendResult<Integer>> source) {
        AtomicReference<Disposable> connection = new AtomicReference<>();
        ConnectableFlux<KafkaSendResult<Integer>> result = source
                .doFinally(signal -> sends.remove(connection.get()))
                .subscribeOn(Schedulers.boundedElastic()).publish();
        synchronized (lifecycle) {
            if (closed) {
                throw new IllegalStateException("Kafka service is closed");
            }
            result.connect(disposable -> {
                connection.set(disposable);
                sends.add(disposable);
            });
        }
        return result;
    }

    public List<Flux<KafkaRecord<String, Object>>> createConsumeStreams(String consumerName, String topic, int numOfConsumer,
                                                                       Duration maxBackoff, Consumer<KafkaRecord<String, Object>> processor) {
        List<Flux<KafkaRecord<String, Object>>> streams = new LinkedList<>();
        for (int index = 0; index < numOfConsumer; index++) {
            streams.add(startSafeConsume(consumerName, Collections.singletonList(topic), processor, maxBackoff));
        }
        return streams;
    }

    public List<Disposable> startConsumerStreams(List<Flux<KafkaRecord<String, Object>>> streams) {
        List<Disposable> subscribers = new ArrayList<>();
        for (Flux<KafkaRecord<String, Object>> stream : streams) {
            subscribers.add(stream.subscribe());
        }
        return subscribers;
    }

    @PreDestroy
    private void shutdown() {
        List<ConsumerSubscription<?, ?>> subscriptions;
        List<KafkaProducer<?, ?>> handles;
        synchronized (lifecycle) {
            if (closed) {
                return;
            }
            closed = true;
            subscriptions = new ArrayList<>(consumers);
            handles = new ArrayList<>(producers);
        }
        shutdownSignal.tryEmitEmpty();
        sends.forEach(Disposable::dispose);
        sends.clear();
        subscriptions.forEach(ConsumerSubscription::close);
        try {
            CompletableFuture.allOf(subscriptions.stream().map(subscription -> subscription.stopped)
                    .toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
        } catch (Exception failure) {
            log.error("Kafka consumers did not finish closing", failure);
        }
        for (KafkaProducer<?, ?> producer : handles) {
            try {
                producer.close();
            } catch (RuntimeException failure) {
                log.error("Kafka producer close failed", failure);
            }
        }
        producers.clear();
        kafkaSenders.clear();
    }

    private static final class ProducerHandle<K, V> implements KafkaProducer<K, V> {
        private final KafkaTemplate<K, V> template;
        private final DefaultKafkaProducerFactory<K, V> factory;
        private final AtomicBoolean closed = new AtomicBoolean();

        private ProducerHandle(KafkaTemplate<K, V> template, DefaultKafkaProducerFactory<K, V> factory) {
            this.template = template;
            this.factory = factory;
        }

        @Override
        public <T> Flux<KafkaSendResult<T>> send(Publisher<? extends KafkaSendRecord<K, V, T>> records) {
            return Flux.defer(() -> {
                if (closed.get()) {
                    return Flux.error(new IllegalStateException("Kafka producer is closed"));
                }
                return Flux.from(records).concatMap(record -> Flux.defer(() -> {
                    if (closed.get()) {
                        return Flux.error(new IllegalStateException("Kafka producer is closed"));
                    }
                    Mono<SendResult<K, V>> completion = Mono.defer(() -> Mono.fromFuture(template.send(record), true));
                    return completion.<KafkaSendResult<T>>map(result -> new SendOutcome<>(result.getRecordMetadata(), null,
                                    record.correlationMetadata()))
                            .flux().onErrorResume(failure -> {
                                Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                                        ? failure.getCause() : failure;
                                Exception exception = cause instanceof Exception ? (Exception) cause : new RuntimeException(cause);
                                return Flux.concat(Mono.just(new SendOutcome<T>(null, exception, record.correlationMetadata())),
                                        Mono.error(cause));
                            });
                }), 1);
            });
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    template.destroy();
                } finally {
                    factory.destroy();
                }
            }
        }
    }

    private record SendOutcome<T>(RecordMetadata recordMetadata, Exception exception,
                                  T correlationMetadata) implements KafkaSendResult<T> { }

    /** One container, bounded delivery worker and assignment-fenced commit state per Flux subscription. */
    private static final class ConsumerSubscription<K, V> implements
            AcknowledgingConsumerAwareMessageListener<K, V>, ConsumerAwareRebalanceListener, ConsumerSeekAware {
        private final FluxSink<KafkaRecord<K, V>> sink;
        private final KafkaMessageListenerContainer<K, V> container;
        private final boolean autoCommit;
        private final Runnable onClose;
        private final ArrayBlockingQueue<KafkaRecord<K, V>> queue = new ArrayBlockingQueue<>(MAX_POLL_RECORDS * 2);
        private final Map<TopicPartition, Assignment> assignments = new HashMap<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger drainWork = new AtomicInteger();
        // Existing callbacks may wait for a broker-confirmed commit on the consumer thread.
        private final Scheduler scheduler = Schedulers.newBoundedElastic(1, 1, "xln-kafka-delivery");
        private final Scheduler.Worker worker = scheduler.createWorker();
        private final CompletableFuture<Void> stopped = new CompletableFuture<>();
        private org.apache.kafka.clients.consumer.Consumer<?, ?> consumer;
        private int pendingCommitCount;

        private ConsumerSubscription(FluxSink<KafkaRecord<K, V>> sink, KafkaMessageListenerContainer<K, V> container,
                                     boolean autoCommit, Runnable onClose) {
            this.sink = sink;
            this.container = container;
            this.autoCommit = autoCommit;
            this.onClose = onClose;
            sink.onRequest(demand -> requestDrain());
            sink.onDispose(this::close);
        }

        private synchronized void start() {
            if (!closed.get()) {
                try {
                    if (sink.requestedFromDownstream() == 0) {
                        container.pause();
                    }
                    container.start();
                } catch (RuntimeException failure) {
                    fail(failure);
                }
            }
        }

        @Override
        public void onMessage(ConsumerRecord<K, V> record, Acknowledgment acknowledgment,
                              org.apache.kafka.clients.consumer.Consumer<?, ?> consumer) {
            synchronized (this) {
                if (closed.get()) {
                    return;
                }
                this.consumer = consumer;
                TopicPartition partition = new TopicPartition(record.topic(), record.partition());
                Assignment assignment = assignments.computeIfAbsent(partition, Assignment::new);
                if (autoCommit) {
                    assignment.acknowledgedThrough = record.offset();
                } else {
                    assignment.progress.put(record.offset(), false);
                }
                KafkaRecord<K, V> received = new KafkaRecord<>(record,
                        new RecordOffset(assignment, record.offset(), acknowledgment));
                if (!queue.offer(received)) {
                    fail(new IllegalStateException("Kafka bounded delivery queue is full"));
                    return;
                }
                if (queue.size() >= MAX_POLL_RECORDS || sink.requestedFromDownstream() == 0) {
                    container.pause();
                }
            }
            requestDrain();
            flushCommits();
        }

        private void requestDrain() {
            if (!closed.get() && drainWork.getAndIncrement() == 0) {
                worker.schedule(this::drain);
            }
        }

        private void drain() {
            int missed = 1;
            do {
                while (!closed.get() && sink.requestedFromDownstream() > 0) {
                    KafkaRecord<K, V> record = queue.poll();
                    if (record == null) {
                        break;
                    }
                    boolean valid;
                    synchronized (this) {
                        valid = ((RecordOffset) record.receiverOffset()).valid();
                    }
                    if (valid) {
                        sink.next(record);
                    }
                }
                if (!closed.get()) {
                    if (sink.requestedFromDownstream() == 0 || queue.size() >= MAX_POLL_RECORDS) {
                        container.pause();
                    } else {
                        container.resume();
                    }
                }
                missed = drainWork.addAndGet(-missed);
            } while (missed != 0 && !closed.get());
        }

        @Override
        public synchronized void onPartitionsAssigned(org.apache.kafka.clients.consumer.Consumer<?, ?> consumer,
                                                       Collection<TopicPartition> partitions) {
            this.consumer = consumer;
            if (!closed.get()) {
                partitions.forEach(partition -> assignments.computeIfAbsent(partition, Assignment::new));
            }
        }

        @Override
        public void onPartitionsRevokedBeforeCommit(org.apache.kafka.clients.consumer.Consumer<?, ?> consumer,
                                                    Collection<TopicPartition> partitions) {
            revoke(partitions);
        }

        @Override
        public void onPartitionsLost(org.apache.kafka.clients.consumer.Consumer<?, ?> consumer,
                                     Collection<TopicPartition> partitions) {
            revoke(partitions);
        }

        @Override
        public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
            revoke(partitions);
        }

        private synchronized void revoke(Collection<TopicPartition> partitions) {
            if (partitions == null) {
                return;
            }
            for (TopicPartition partition : partitions) {
                Assignment assignment = assignments.remove(partition);
                if (assignment != null) {
                    assignment.active = false;
                    failWaiters(assignment, new IllegalStateException("Kafka partition assignment was revoked"));
                }
            }
            queue.removeIf(record -> !((RecordOffset) record.receiverOffset()).valid());
        }

        @Override
        public void onIdleContainer(Map<TopicPartition, Long> assignments, ConsumerSeekCallback callback) {
            // Spring invokes this on the consumer thread even while delivery/async acknowledgments pause polling.
            flushCommits();
        }

        private synchronized void flushCommits() {
            if (closed.get() || consumer == null) {
                return;
            }
            for (Assignment assignment : assignments.values()) {
                if (!assignment.active || assignment.inFlight || assignment.waiters.isEmpty()
                        || assignment.waiters.stream().noneMatch(waiter -> waiter.offset <= assignment.acknowledgedThrough)) {
                    continue;
                }
                long target = assignment.acknowledgedThrough;
                assignment.inFlight = true;
                try {
                    consumer.commitAsync(Map.of(assignment.partition, new OffsetAndMetadata(target + 1)),
                            (offsets, failure) -> committed(assignment, target, failure));
                } catch (RuntimeException failure) {
                    committed(assignment, target, failure);
                }
            }
        }

        private synchronized void committed(Assignment assignment, long target, Exception failure) {
            if (closed.get() || !assignment.active || assignments.get(assignment.partition) != assignment) {
                return;
            }
            assignment.inFlight = false;
            if (failure instanceof RetriableException && ++assignment.consecutiveCommitFailures < MAX_COMMIT_ATTEMPTS) {
                // Keep confirmation pending. The next consumer-thread flush retries the latest
                // contiguous acknowledgment, after normal polling can rediscover the coordinator.
                return;
            }
            if (failure == null) {
                assignment.consecutiveCommitFailures = 0;
                assignment.confirmedThrough = Math.max(assignment.confirmedThrough, target);
            }
            List<CommitWaiter> completed = new ArrayList<>();
            assignment.waiters.removeIf(waiter -> {
                if (waiter.offset <= target) {
                    completed.add(waiter);
                    return true;
                }
                return false;
            });
            pendingCommitCount -= completed.size();
            for (CommitWaiter waiter : completed) {
                if (failure == null) {
                    waiter.completion.tryEmitEmpty();
                } else {
                    waiter.completion.tryEmitError(failure);
                }
            }
        }

        private void fail(Throwable failure) {
            close(failure);
        }

        private void close() {
            close(new IllegalStateException("Kafka subscription is closed"));
        }

        private void close(Throwable failure) {
            synchronized (this) {
                if (!closed.compareAndSet(false, true)) {
                    return;
                }
                for (Assignment assignment : assignments.values()) {
                    assignment.active = false;
                    failWaiters(assignment, failure);
                }
                assignments.clear();
                queue.clear();
            }
            worker.dispose();
            scheduler.dispose();
            sink.error(failure);
            container.stop(() -> {
                onClose.run();
                stopped.complete(null);
            });
        }

        private void failWaiters(Assignment assignment, Throwable failure) {
            List<CommitWaiter> pending = new ArrayList<>(assignment.waiters);
            assignment.waiters.clear();
            pendingCommitCount -= pending.size();
            for (CommitWaiter waiter : pending) {
                waiter.completion.tryEmitError(failure);
            }
        }

        private final class RecordOffset implements KafkaOffset {
            private final Assignment assignment;
            private final long offset;
            private final Acknowledgment acknowledgment;
            private boolean acknowledged;
            private Sinks.One<Void> confirmation;

            private RecordOffset(Assignment assignment, long offset, Acknowledgment acknowledgment) {
                this.assignment = assignment;
                this.offset = offset;
                this.acknowledgment = acknowledgment;
            }

            private boolean valid() {
                return !closed.get() && assignment.active && assignments.get(assignment.partition) == assignment;
            }

            @Override
            public TopicPartition topicPartition() {
                return assignment.partition;
            }

            @Override
            public long offset() {
                return offset;
            }

            @Override
            public void acknowledge() {
                synchronized (ConsumerSubscription.this) {
                    if (!valid()) {
                        throw new IllegalStateException("Kafka offset belongs to a revoked or closed subscription");
                    }
                    if (!acknowledged) {
                        if (!autoCommit) {
                            Objects.requireNonNull(acknowledgment, "Manual Kafka acknowledgment").acknowledge();
                            assignment.progress.put(offset, true);
                            while (!assignment.progress.isEmpty() && assignment.progress.firstEntry().getValue()) {
                                assignment.acknowledgedThrough = assignment.progress.pollFirstEntry().getKey();
                            }
                        }
                        acknowledged = true;
                    }
                }
            }

            @Override
            public Mono<Void> commit() {
                return Mono.defer(() -> {
                    synchronized (ConsumerSubscription.this) {
                        if (!valid()) {
                            return Mono.error(new IllegalStateException("Kafka offset belongs to a revoked or closed subscription"));
                        }
                        acknowledge();
                        if (assignment.confirmedThrough >= offset) {
                            return Mono.empty();
                        }
                        if (confirmation == null) {
                            if (pendingCommitCount >= MAX_POLL_RECORDS * 2) {
                                return Mono.error(new IllegalStateException("Kafka bounded commit queue is full"));
                            }
                            confirmation = Sinks.one();
                            assignment.waiters.add(new CommitWaiter(offset, confirmation));
                            pendingCommitCount++;
                        }
                        return confirmation.asMono();
                    }
                });
            }
        }
    }

    private static final class Assignment {
        private final TopicPartition partition;
        private final TreeMap<Long, Boolean> progress = new TreeMap<>();
        private final List<CommitWaiter> waiters = new ArrayList<>();
        private long acknowledgedThrough = -1;
        private long confirmedThrough = -1;
        private boolean active = true;
        private boolean inFlight;
        private int consecutiveCommitFailures;

        private Assignment(TopicPartition partition) {
            this.partition = partition;
        }
    }

    private record CommitWaiter(long offset, Sinks.One<Void> completion) { }
}
