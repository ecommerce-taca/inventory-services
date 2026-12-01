package com.taca.inventory.reservation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

public record CommitReservationRequest(
        @JsonProperty("order_id") UUID orderId,
        @JsonProperty("reason") String reason
) {
}
