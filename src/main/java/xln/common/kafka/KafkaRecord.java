package xln.common.kafka;

import org.apache.kafka.clients.consumer.ConsumerRecord;

/** A native consumer record whose offset belongs to one subscription assignment. */
public final class KafkaRecord<K, V> extends ConsumerRecord<K, V> {
    private final KafkaOffset receiverOffset;

    public KafkaRecord(ConsumerRecord<K, V> record, KafkaOffset receiverOffset) {
        super(record.topic(), record.partition(), record.offset(), record.timestamp(), record.timestampType(),
                record.serializedKeySize(), record.serializedValueSize(), record.key(), record.value(),
                record.headers(), record.leaderEpoch(), record.deliveryCount());
        this.receiverOffset = receiverOffset;
    }

    public KafkaOffset receiverOffset() {
        return receiverOffset;
    }
}
