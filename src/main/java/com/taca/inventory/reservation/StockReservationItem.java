package com.taca.inventory.reservation;

import java.time.Instant;
import java.util.UUID;

public record StockReservationItem(
        UUID id,
        UUID reservationId,
        UUID skuId,
        long quantity,
        Instant createdAt
) {
}
