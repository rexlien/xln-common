package xln.common.kafka;

import org.apache.kafka.clients.producer.ProducerRecord;

/** A native Kafka record with application correlation metadata. */
public final class KafkaSendRecord<K, V, T> extends ProducerRecord<K, V> {
    private final T correlationMetadata;

    private KafkaSendRecord(ProducerRecord<K, V> record, T correlationMetadata) {
        super(record.topic(), record.partition(), record.timestamp(), record.key(), record.value(), record.headers());
        this.correlationMetadata = correlationMetadata;
    }

    public static <K, V, T> KafkaSendRecord<K, V, T> create(ProducerRecord<K, V> record, T correlationMetadata) {
        return new KafkaSendRecord<>(record, correlationMetadata);
    }

    public T correlationMetadata() {
        return correlationMetadata;
    }
}
