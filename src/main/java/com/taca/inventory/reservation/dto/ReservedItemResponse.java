package com.taca.inventory.reservation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

public record ReservedItemResponse(
        @JsonProperty("sku_id") UUID skuId,
        @JsonProperty("quantity") long quantity,
        @JsonProperty("available_after") long availableAfter
) {
}
