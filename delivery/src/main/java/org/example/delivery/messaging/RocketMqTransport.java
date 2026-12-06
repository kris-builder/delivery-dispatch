package org.example.delivery.messaging;

public interface RocketMqTransport {
    enum Result { DONE, RETRY, DLQ }

    // Acknowledgment must reflect the durable consumer outcome for the local relay.
    Result send(OutboxMessage message);
}
