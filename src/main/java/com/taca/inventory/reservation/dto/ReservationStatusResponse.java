package com.taca.inventory.reservation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.inventory.reservation.ReservationStatus;
import java.time.Instant;
import java.util.UUID;

public record ReservationStatusResponse(
        @JsonProperty("reservation_id") UUID reservationId,
        @JsonProperty("order_id") UUID orderId,
        ReservationStatus status,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("committed_at") Instant committedAt,
        @JsonProperty("released_at") Instant releasedAt,
        @JsonProperty("expired_at") Instant expiredAt
) { }
