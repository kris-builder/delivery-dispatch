package org.example.delivery.messaging;

import java.util.Arrays;
import org.springframework.stereotype.Component;

@Component
class LocalRocketMqTransport implements RocketMqTransport {
    private final MqDedupStore dedup;
    private final Object[] partitions = new Object[16];

    LocalRocketMqTransport(MqDedupStore dedup) {
        this.dedup = dedup;
        Arrays.setAll(partitions, index -> new Object());
    }

    @Override
    public Result send(OutboxMessage message) {
        var partition = partitions[Math.floorMod(message.shardingKey().hashCode(), partitions.length)];
        synchronized (partition) {
            return dedup.consume(message);
        }
    }
}
