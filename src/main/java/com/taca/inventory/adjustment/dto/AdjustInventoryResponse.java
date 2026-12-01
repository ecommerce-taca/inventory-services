package com.taca.inventory.adjustment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

public record AdjustInventoryResponse(
        @JsonProperty("sku_id") UUID skuId,
        @JsonProperty("available_qty") long availableQty,
        @JsonProperty("reserved_qty") long reservedQty,
        @JsonProperty("version") long version
) {
}