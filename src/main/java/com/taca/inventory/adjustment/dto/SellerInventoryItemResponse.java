package com.taca.inventory.adjustment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.inventory.balance.InventoryItemStatus;
import java.time.Instant;
import java.util.UUID;

public record SellerInventoryItemResponse(
        @JsonProperty("sku_id") UUID skuId,
        @JsonProperty("product_id") UUID productId,
        @JsonProperty("seller_sku") String sellerSku,
        @JsonProperty("available_qty") long availableQty,
        @JsonProperty("reserved_qty") long reservedQty,
        @JsonProperty("status") InventoryItemStatus status,
        @JsonProperty("low_stock") boolean lowStock,
        @JsonProperty("version") long version,
        @JsonProperty("updated_at") Instant updatedAt
) {
}