package com.taca.inventory.movement;

import java.util.UUID;

public record ReconciliationResult(
        UUID skuId,
        long balanceAvailable,
        long balanceReserved,
        long ledgerAvailable,
        long ledgerReserved,
        boolean matched
) {
}
