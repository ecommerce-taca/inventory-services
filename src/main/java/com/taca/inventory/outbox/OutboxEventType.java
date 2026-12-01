package com.taca.inventory.outbox;

public final class OutboxEventType {

    public static final String RESERVATION_CREATED = "inventory.reservation.created";
    public static final String RESERVATION_COMMITTED = "inventory.reservation.committed";
    public static final String RESERVATION_RELEASED = "inventory.reservation.released";
    public static final String RESERVATION_EXPIRED = "inventory.reservation.expired";
    public static final String STOCK_SNAPSHOT_UPDATED = "inventory.stock_snapshot.updated";
    public static final String INVENTORY_ADJUSTED = "inventory.adjusted";

    private OutboxEventType() {
    }
}