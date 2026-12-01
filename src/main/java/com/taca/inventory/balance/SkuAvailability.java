package com.taca.inventory.balance;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.UUID;

public record SkuAvailability(
        @JsonProperty("sku_id") UUID skuId,
        @JsonProperty("available_qty") long availableQty,
        @JsonProperty("status") InventoryItemStatus status,
        @JsonProperty("as_of") Instant asOf
) {
}
