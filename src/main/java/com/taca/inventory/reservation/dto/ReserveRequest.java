package com.taca.inventory.reservation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ReserveRequest(
        @JsonProperty("order_intent_id") UUID orderIntentId,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("items") List<ReserveItemRequest> items
) {
}
