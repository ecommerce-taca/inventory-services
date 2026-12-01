package com.taca.inventory.reservation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.reservation.ReservationStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OutboxPayloads {

    private OutboxPayloads() {
    }

    public record StockSnapshotUpdated(
            @JsonProperty("sku_id") UUID skuId,
            @JsonProperty("product_id") UUID productId,
            @JsonProperty("shop_id") UUID shopId,
            @JsonProperty("status") InventoryItemStatus status,
            @JsonProperty("available_qty") long availableQty,
            @JsonProperty("reserved_qty") long reservedQty,
            @JsonProperty("committed_qty") long committedQty,
            @JsonProperty("version") long version,
            @JsonProperty("source_version") long sourceVersion,
            @JsonProperty("as_of") Instant asOf
    ) {
        public static StockSnapshotUpdated from(InventoryBalance balance, Instant asOf) {
            return new StockSnapshotUpdated(
                    balance.skuId(),
                    balance.productId(),
                    balance.shopId(),
                    balance.status(),
                    balance.qtyAvailable(),
                    balance.qtyReserved(),
                    0L,
                    balance.version(),
                    balance.sourceVersion(),
                    asOf
            );
        }
    }

    public record ReservationItemPayload(
            @JsonProperty("sku_id") UUID skuId,
            @JsonProperty("quantity") long quantity
    ) {
    }

    public record ReservationCreated(
            @JsonProperty("reservation_id") UUID reservationId,
            @JsonProperty("order_intent_id") UUID orderIntentId,
            @JsonProperty("status") ReservationStatus status,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("items") List<ReservationItemPayload> items,
            @JsonProperty("created_at") Instant createdAt
    ) {
    }

    public record ReservationCommitted(
            @JsonProperty("reservation_id") UUID reservationId,
            @JsonProperty("order_intent_id") UUID orderIntentId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("status") ReservationStatus status,
            @JsonProperty("reason") String reason,
            @JsonProperty("committed_at") Instant committedAt
    ) {
    }

    public record ReservationReleased(
            @JsonProperty("reservation_id") UUID reservationId,
            @JsonProperty("order_intent_id") UUID orderIntentId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("previous_status") ReservationStatus previousStatus,
            @JsonProperty("status") ReservationStatus status,
            @JsonProperty("reason") String reason,
            @JsonProperty("released_at") Instant releasedAt
    ) {
    }
    public record ReservationExpired(
            @JsonProperty("reservation_id") UUID reservationId,
            @JsonProperty("order_intent_id") UUID orderIntentId,
            @JsonProperty("status") ReservationStatus status,
            @JsonProperty("expired_at") Instant expiredAt
    ) {
    }

    public record InventoryAdjusted(
            @JsonProperty("sku_id") UUID skuId,
            @JsonProperty("shop_id") UUID shopId,
            @JsonProperty("delta_available") long deltaAvailable,
            @JsonProperty("reason") String reason,
            @JsonProperty("actor_user_id") UUID actorUserId,
            @JsonProperty("movement_id") UUID movementId,
            @JsonProperty("version") long version,
            @JsonProperty("occurred_at") Instant occurredAt
    ) {
    }
}