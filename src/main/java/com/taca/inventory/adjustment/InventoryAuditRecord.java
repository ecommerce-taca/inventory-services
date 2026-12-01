package com.taca.inventory.adjustment;

import java.time.Instant;
import java.util.UUID;

public record InventoryAuditRecord(
        UUID id,
        UUID actorUserId,
        String actorRole,
        UUID shopId,
        UUID skuId,
        String operation,
        String reason,
        String beforeSummaryJson,
        String afterSummaryJson,
        String traceId,
        String requestId,
        Instant occurredAt
) {
}