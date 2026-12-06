package org.example.delivery.messaging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
record RocketMqProperties(@Value("${delivery.rocketmq.enabled:true}") boolean enabled,
                          @Value("${delivery.rocketmq.poll-millis:1000}") long pollMillis) {}
