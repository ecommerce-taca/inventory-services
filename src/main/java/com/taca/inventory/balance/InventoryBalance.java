package com.taca.inventory.balance;

import java.time.Instant;
import java.util.UUID;

public record InventoryBalance(
        UUID id,
        UUID skuId,
        UUID productId,
        UUID shopId,
        String sellerSku,
        InventoryItemStatus status,
        long qtyAvailable,
        long qtyReserved,
        long version,
        long sourceVersion,
        Instant createdAt,
        Instant updatedAt
) {
}
