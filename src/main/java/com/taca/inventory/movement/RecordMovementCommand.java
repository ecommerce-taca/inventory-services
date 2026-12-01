package com.taca.inventory.movement;

import java.time.Instant;
import java.util.UUID;

public record RecordMovementCommand(
        UUID id,
        UUID skuId,
        UUID reservationId,
        UUID orderIntentId,
        long deltaAvailable,
        long deltaReserved,
        MovementReason reason,
        StockAdjustmentSource source,
        UUID actorUserId,
        String referenceId,
        Instant occurredAt
) {
}
