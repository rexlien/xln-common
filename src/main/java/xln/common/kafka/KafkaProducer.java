package xln.common.kafka;

import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;

/** An owned producer handle. Sends and their results retain publisher order. */
public interface KafkaProducer<K, V> extends AutoCloseable {
    <T> Flux<KafkaSendResult<T>> send(Publisher<? extends KafkaSendRecord<K, V, T>> records);

    @Override
    void close();
}
