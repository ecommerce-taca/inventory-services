package com.taca.inventory.movement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidV7;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MovementServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T12:00:00Z");

    @Mock
    private MovementRepository movementRepository;

    private MovementService movementService;

    @BeforeEach
    void setUp() {
        movementService = new MovementService(movementRepository, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void recordMovement_generatesUuidV7AndOccurredAtWhenOmittedAndTrimsReferenceId() {
        UUID skuId = UuidV7.generate();
        when(movementRepository.append(any(StockMovement.class))).thenAnswer(inv -> inv.getArgument(0));

        StockMovement recorded = movementService.recordMovement(new RecordMovementCommand(
                null, skuId, null, null, 10L, 0L,
                MovementReason.ADJUSTMENT, StockAdjustmentSource.SELLER, UuidV7.generate(),
                "  adj-ref-001  ", null
        ));

        assertThat(recorded.id()).isNotNull();
        assertThat(recorded.id().version()).isEqualTo(7);
        assertThat(recorded.occurredAt()).isEqualTo(FIXED_NOW);
        assertThat(recorded.referenceId()).isEqualTo("adj-ref-001");
        verify(movementRepository).append(recorded);
    }

    @Test
    void recordMovement_invalidFieldsOrOutOfRangeDeltas_throwsInvalidInput() {
        UUID skuId = UuidV7.generate();

        assertThat(catchThrowableOfType(InventoryException.class, () -> movementService.recordMovement(null))
                .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        assertThat(catchThrowableOfType(InventoryException.class, () -> movementService.recordMovement(
                new RecordMovementCommand(null, null, null, null, 1L, 0L,
                        MovementReason.INITIALIZE, StockAdjustmentSource.SYSTEM, null, "ref", null)))
                .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        assertThat(catchThrowableOfType(InventoryException.class, () -> movementService.recordMovement(
                new RecordMovementCommand(null, skuId, null, null, 1L, 0L,
                        MovementReason.INITIALIZE, StockAdjustmentSource.SYSTEM, null, "   ", null)))
                .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        assertThat(catchThrowableOfType(InventoryException.class, () -> movementService.recordMovement(
                new RecordMovementCommand(null, skuId, null, null, 1L, 0L,
                        MovementReason.INITIALIZE, StockAdjustmentSource.SYSTEM, null, "x".repeat(129), null)))
                .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        assertThat(catchThrowableOfType(InventoryException.class, () -> movementService.recordMovement(
                new RecordMovementCommand(null, skuId, null, null, 1_000_000_000L, 0L,
                        MovementReason.ADJUSTMENT, StockAdjustmentSource.ADMIN, null, "ref", null)))
                .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        verifyNoInteractions(movementRepository);
    }

    @Test
    void reconcileBalance_returnsMatchedTrueWhenExactAndFalseOnDivergence() {
        UUID skuId = UuidV7.generate();
        InventoryBalance balance = new InventoryBalance(
                UuidV7.generate(), skuId, UuidV7.generate(), UuidV7.generate(),
                "SKU-REC", InventoryItemStatus.ACTIVE, 10L, 5L, 2L, 1L, FIXED_NOW, FIXED_NOW
        );

        when(movementRepository.sumDeltasBySkuId(skuId)).thenReturn(new MovementTotals(10L, 5L));
        ReconciliationResult matched = movementService.reconcileBalance(balance);
        assertThat(matched.matched()).isTrue();
        assertThat(matched.ledgerAvailable()).isEqualTo(10L);
        assertThat(matched.ledgerReserved()).isEqualTo(5L);

        when(movementRepository.sumDeltasBySkuId(skuId)).thenReturn(new MovementTotals(9L, 5L));
        ReconciliationResult mismatched = movementService.reconcileBalance(balance);
        assertThat(mismatched.matched()).isFalse();
        assertThat(mismatched.ledgerAvailable()).isEqualTo(9L);
    }
}
