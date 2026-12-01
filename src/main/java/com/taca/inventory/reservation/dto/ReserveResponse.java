package com.taca.inventory.reservation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.inventory.reservation.ReservationStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ReserveResponse(
        @JsonProperty("reservation_id") UUID reservationId,
        @JsonProperty("status") ReservationStatus status,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("items") List<ReservedItemResponse> items
) {
}
