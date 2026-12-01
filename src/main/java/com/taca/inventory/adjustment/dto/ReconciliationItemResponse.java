package com.taca.inventory.adjustment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.UUID;

public record ReconciliationItemResponse(
        @JsonProperty("sku_id") UUID skuId,
        @JsonProperty("shop_id") UUID shopId,
        @JsonProperty("balance") BalanceSummary balance,
        @JsonProperty("movement_sum") MovementSum movementSum,
        @JsonProperty("active_reservations") long activeReservations,
        @JsonProperty("difference") long difference,
        @JsonProperty("reconciliation_status") String reconciliationStatus,
        @JsonProperty("as_of") Instant asOf
) {
    public record BalanceSummary(
            @JsonProperty("available_qty") long availableQty,
            @JsonProperty("reserved_qty") long reservedQty
    ) {
    }

    public record MovementSum(
            @JsonProperty("delta_available") long deltaAvailable,
            @JsonProperty("delta_reserved") long deltaReserved
    ) {
    }
}