package com.taca.inventory.reservation;

public record ExpirySweepResult(
        boolean lockAcquired,
        int scanned,
        int expired,
        int skipped,
        int failed
) {
}