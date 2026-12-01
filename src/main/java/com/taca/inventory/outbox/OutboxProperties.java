package com.taca.inventory.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "inventory.outbox")
public record OutboxProperties(
        boolean enabled,
        String topic,
        String dlqTopic,
        long pollIntervalMs,
        int batchSize,
        int maxAttempts,
        long backoffMs,
        long sendTimeoutMs
) {
    public OutboxProperties {
        if (topic == null || topic.isBlank()) {
            topic = "inventory.events.v1";
        }
        if (dlqTopic == null || dlqTopic.isBlank()) {
            dlqTopic = "inventory.events.v1.dlq";
        }
        if (pollIntervalMs <= 0) {
            pollIntervalMs = 1_000L;
        }
        if (batchSize <= 0) {
            batchSize = 100;
        }
        if (maxAttempts <= 0) {
            maxAttempts = 3;
        }
        if (backoffMs < 0) {
            backoffMs = 2_000L;
        }
        if (sendTimeoutMs <= 0) {
            sendTimeoutMs = 5_000L;
        }
    }
}