package com.taca.inventory.movement;

public record MovementTotals(
        long sumDeltaAvailable,
        long sumDeltaReserved
) {
}
