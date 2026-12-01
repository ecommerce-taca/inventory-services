package com.taca.inventory.outbox;

import java.time.Instant;
import java.util.UUID;

public record OutboxEventRow(
        UUID id,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        String topic,
        String payload,
        String traceparent,
        String tracestate,
        String requestId,
        int attemptCount,
        Instant occurredAt
) {
}