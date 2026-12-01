package com.taca.inventory.reservation;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "inventory.expiry")
public record ExpiryProperties(
        boolean enabled,
        int batchSize,
        long intervalMs,
        String lockName,
        int lockTimeoutSeconds
) {
    public ExpiryProperties {
        if (batchSize <= 0) {
            batchSize = 500;
        }
        if (intervalMs <= 0) {
            intervalMs = 30_000L;
        }
        if (lockName == null || lockName.isBlank()) {
            lockName = "inventory:reservation-expiry";
        }
        if (lockTimeoutSeconds < 0) {
            lockTimeoutSeconds = 0;
        }
    }
}