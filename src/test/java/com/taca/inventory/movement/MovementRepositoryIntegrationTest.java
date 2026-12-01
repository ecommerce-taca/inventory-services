package com.taca.inventory.movement;

import static org.assertj.core.api.Assertions.assertThat;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.support.AbstractMySqlIntegrationTest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

class MovementRepositoryIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired
    private MovementRepository movementRepository;

    @Autowired
    private MovementService movementService;

    @Autowired
    private BalanceRepository balanceRepository;

    static Stream<UUID> seededSkus() {
        return Stream.of(SKU_A, SKU_B, SKU_C, SKU_D);
    }

    @ParameterizedTest
    @MethodSource("seededSkus")
    void reconcileBalance_returnsMatchedTrueForAllPhase1SeededSkus(UUID seededSkuId) {
        InventoryBalance balance = balanceRepository.findBySkuId(seededSkuId).orElseThrow();
        ReconciliationResult result = movementService.reconcileBalance(balance);

        assertThat(result.skuId()).isEqualTo(seededSkuId);
        assertThat(result.matched()).isTrue();
        assertThat(result.ledgerAvailable()).isEqualTo(result.balanceAvailable());
        assertThat(result.ledgerReserved()).isEqualTo(result.balanceReserved());
    }

    @Test
    void append_persistsImmutableRowsOrderedByOccurredAtAndIdAndSumsDeltasAccurately() {
        UUID freshSkuId = UuidV7.generate();
        Instant now = Instant.now();
        InventoryBalance fresh = new InventoryBalance(
                UuidV7.generate(), freshSkuId, UuidV7.generate(), UuidV7.generate(),
                "MOV-SKU-1", InventoryItemStatus.ACTIVE, 0L, 0L, 0L, 1L, now, now
        );
        assertThat(balanceRepository.insertIfAbsent(fresh)).isEqualTo(1);

        Instant earlier = Instant.parse("2026-12-01T09:00:00Z");
        Instant later = Instant.parse("2026-12-01T10:00:00Z");

        UUID idLow = UUID.fromString("01938000-0000-7000-8000-000000009001");
        UUID idMid = UUID.fromString("01938000-0000-7000-8000-000000009002");
        UUID idHigh = UUID.fromString("01938000-0000-7000-8000-000000009003");

        movementRepository.append(new StockMovement(
                idHigh, freshSkuId, null, null, -4L, 4L,
                MovementReason.RESERVE, StockAdjustmentSource.SYSTEM, null, "res-1", later));
        movementRepository.append(new StockMovement(
                idMid, freshSkuId, null, null, 20L, 0L,
                MovementReason.INITIALIZE, StockAdjustmentSource.SYSTEM, null, "init-1", earlier));
        movementRepository.append(new StockMovement(
                idLow, freshSkuId, null, null, 10L, 0L,
                MovementReason.ADJUSTMENT, StockAdjustmentSource.SELLER, UuidV7.generate(), "adj-1", later));

        List<StockMovement> ordered = movementRepository.findBySkuId(freshSkuId);
        assertThat(ordered).extracting(StockMovement::id).containsExactly(idMid, idLow, idHigh);

        MovementTotals totals = movementRepository.sumDeltasBySkuId(freshSkuId);
        assertThat(totals.sumDeltaAvailable()).isEqualTo(26L);
        assertThat(totals.sumDeltaReserved()).isEqualTo(4L);
    }
}
