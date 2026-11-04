package xln.common.kafka;

import org.apache.kafka.clients.producer.RecordMetadata;

/** Send completion; a failed result precedes the publisher's terminal error. */
public interface KafkaSendResult<T> {
    RecordMetadata recordMetadata();

    Exception exception();

    T correlationMetadata();
}
