package com.taca.inventory.reservation;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderCancelledEvent(
        @JsonProperty("event_type") String eventType,
        @JsonProperty("reservation_id") UUID reservationId,
        @JsonProperty("order_id") UUID orderId,
        @JsonProperty("reason") String reason
) {
}