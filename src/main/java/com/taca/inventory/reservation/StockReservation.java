package com.taca.inventory.reservation;

import java.time.Instant;
import java.util.UUID;

public record StockReservation(
        UUID id,
        UUID orderIntentId,
        UUID orderId,
        String idempotencyKey,
        ReservationStatus status,
        Instant expiresAt,
        Instant committedAt,
        Instant releasedAt,
        String releaseReason,
        Instant expiredAt,
        Instant createdAt,
        Instant updatedAt
) {
}
