package xln.common.kafka;

import org.apache.kafka.common.TopicPartition;
import reactor.core.publisher.Mono;

public interface KafkaOffset {
    TopicPartition topicPartition();

    long offset();

    /** Mark processing complete. This does not confirm a broker commit. */
    void acknowledge();

    /** Mark processing complete and await broker confirmation, preserving earlier unacknowledged records. */
    Mono<Void> commit();
}
