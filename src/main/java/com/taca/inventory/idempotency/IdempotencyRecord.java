package com.taca.inventory.idempotency;

import java.time.Instant;

public record IdempotencyRecord(
        String idempotencyKey,
        String operation,
        String callerScope,
        String requestHash,
        Integer responseStatus,
        String responseSnapshot,
        String status,
        Instant createdAt,
        Instant expiresAt
) {
}
