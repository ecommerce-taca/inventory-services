package com.taca.inventory.skuprojection;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.inventory.balance.InventoryItemStatus;
import java.util.Locale;
import java.util.UUID;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ProductSkuEvent(
        @JsonProperty("event_type") String eventType,
        @JsonProperty("sku_id") UUID skuId,
        @JsonProperty("product_id") UUID productId,
        @JsonProperty("shop_id") UUID shopId,
        @JsonProperty("seller_sku") String sellerSku,
        @JsonProperty("status") InventoryItemStatus status,
        @JsonProperty("source_version") long sourceVersion
) {
    public static InventoryItemStatus mapStatus(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return null;
        }
        return switch (rawStatus.trim().toUpperCase(Locale.ROOT)) {
            case "ACTIVE" -> InventoryItemStatus.ACTIVE;
            case "DISABLED", "INACTIVE", "DRAFT" -> InventoryItemStatus.DISABLED;
            case "ARCHIVED" -> InventoryItemStatus.ARCHIVED;
            default -> null;
        };
    }
}
