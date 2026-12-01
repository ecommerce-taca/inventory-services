package com.taca.inventory.reservation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.inventory.reservation.ReservationStatus;
import java.time.Instant;
import java.util.UUID;

public record ReleaseReservationResponse(
        @JsonProperty("reservation_id") UUID reservationId,
        @JsonProperty("status") ReservationStatus status,
        @JsonProperty("reason") String reason,
        @JsonProperty("released_at") Instant releasedAt
) {
}
