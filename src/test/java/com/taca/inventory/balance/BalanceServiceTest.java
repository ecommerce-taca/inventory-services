package com.taca.inventory.balance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidV7;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;

@ExtendWith(MockitoExtension.class)
class BalanceServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Instant CREATED_AT = Instant.parse("2026-11-01T00:00:00Z");

    @Mock
    private BalanceRepository balanceRepository;

    private BalanceService balanceService;

    @BeforeEach
    void setUp() {
        balanceService = new BalanceService(balanceRepository, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    private InventoryBalance balance(UUID skuId, InventoryItemStatus status, long available, long reserved, long version) {
        return new InventoryBalance(
                UuidV7.generate(),
                skuId,
                UuidV7.generate(),
                UuidV7.generate(),
                "SKU-" + skuId.toString().substring(0, 8),
                status,
                available,
                reserved,
                version,
                1L,
                CREATED_AT,
                CREATED_AT
        );
    }

    @Nested
    @DisplayName("getAvailability")
    class GetAvailabilityTests {

        @Test
        void getAvailability_returnsRequestedSkusInOrderIncludingDisabledAndArchived() {
            UUID activeSku = UuidV7.generate();
            UUID disabledSku = UuidV7.generate();
            UUID archivedSku = UuidV7.generate();

            when(balanceRepository.findAllBySkuIds(List.of(activeSku, disabledSku, archivedSku)))
                    .thenReturn(List.of(
                            balance(archivedSku, InventoryItemStatus.ARCHIVED, 0L, 0L, 1L),
                            balance(activeSku, InventoryItemStatus.ACTIVE, 50L, 5L, 3L),
                            balance(disabledSku, InventoryItemStatus.DISABLED, 12L, 0L, 2L)
                    ));

            List<SkuAvailability> result = balanceService.getAvailability(List.of(activeSku, disabledSku, archivedSku));

            assertThat(result).containsExactly(
                    new SkuAvailability(activeSku, 50L, InventoryItemStatus.ACTIVE, FIXED_NOW),
                    new SkuAvailability(disabledSku, 12L, InventoryItemStatus.DISABLED, FIXED_NOW),
                    new SkuAvailability(archivedSku, 0L, InventoryItemStatus.ARCHIVED, FIXED_NOW)
            );
        }

        @Test
        void getAvailability_deduplicatesPreservingOrder() {
            UUID skuA = UuidV7.generate();
            UUID skuB = UuidV7.generate();

            when(balanceRepository.findAllBySkuIds(List.of(skuA, skuB)))
                    .thenReturn(List.of(
                            balance(skuB, InventoryItemStatus.ACTIVE, 20L, 0L, 1L),
                            balance(skuA, InventoryItemStatus.ACTIVE, 10L, 0L, 1L)
                    ));

            List<SkuAvailability> result = balanceService.getAvailability(List.of(skuA, skuB, skuA));

            assertThat(result)
                    .extracting(SkuAvailability::skuId, SkuAvailability::availableQty)
                    .containsExactly(Tuple.tuple(skuA, 10L), Tuple.tuple(skuB, 20L));
        }

        @Test
        void getAvailability_moreThan100BeforeDedup_throwsInvalidInput() {
            UUID repeated = UuidV7.generate();
            List<UUID> overLimit = IntStream.range(0, 101).mapToObj(i -> repeated).toList();

            InventoryException ex = catchThrowableOfType(
                    InventoryException.class,
                    () -> balanceService.getAvailability(overLimit)
            );
            assertThat(ex).isNotNull();
            assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);
            verifyNoInteractions(balanceRepository);
        }

        @Test
        void getAvailability_nullEmptyOrNullElement_throwsInvalidInput() {
            assertThat(catchThrowableOfType(InventoryException.class, () -> balanceService.getAvailability(null))
                    .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);
            assertThat(catchThrowableOfType(InventoryException.class, () -> balanceService.getAvailability(List.of()))
                    .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

            List<UUID> withNull = new ArrayList<>();
            withNull.add(UuidV7.generate());
            withNull.add(null);
            assertThat(catchThrowableOfType(InventoryException.class, () -> balanceService.getAvailability(withNull))
                    .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);
            verifyNoInteractions(balanceRepository);
        }

        @Test
        void getAvailability_missingSku_throwsSkuNotFound() {
            UUID existing = UuidV7.generate();
            UUID missing = UuidV7.generate();
            when(balanceRepository.findAllBySkuIds(anyList()))
                    .thenReturn(List.of(balance(existing, InventoryItemStatus.ACTIVE, 10L, 0L, 1L)));

            InventoryException ex = catchThrowableOfType(
                    InventoryException.class,
                    () -> balanceService.getAvailability(List.of(existing, missing))
            );
            assertThat(ex).isNotNull();
            assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVENTORY_SKU_NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("applyBalanceMutation and typed operations")
    class MutationTests {

        @Test
        void reserveCommitReleaseAndReleaseCommitted_applyExactDeltasAndIncrementVersion() {
            UUID skuId = UuidV7.generate();
            when(balanceRepository.findBySkuId(skuId))
                    .thenReturn(Optional.of(balance(skuId, InventoryItemStatus.ACTIVE, 10L, 5L, 2L)));
            when(balanceRepository.compareAndSetBalance(eq(skuId), eq(2L), anyLong(), anyLong())).thenReturn(1);

            InventoryBalance reserved = balanceService.reserveBalance(skuId, 2L, 3L);
            assertThat(reserved.qtyAvailable()).isEqualTo(7L);
            assertThat(reserved.qtyReserved()).isEqualTo(8L);
            assertThat(reserved.version()).isEqualTo(3L);

            InventoryBalance committed = balanceService.commitBalance(skuId, 2L, 3L);
            assertThat(committed.qtyAvailable()).isEqualTo(10L);
            assertThat(committed.qtyReserved()).isEqualTo(2L);

            InventoryBalance released = balanceService.releaseBalance(skuId, 2L, 3L);
            assertThat(released.qtyAvailable()).isEqualTo(13L);
            assertThat(released.qtyReserved()).isEqualTo(2L);

            InventoryBalance releaseCommitted = balanceService.releaseCommittedBalance(skuId, 2L, 3L);
            assertThat(releaseCommitted.qtyAvailable()).isEqualTo(13L);
            assertThat(releaseCommitted.qtyReserved()).isEqualTo(5L);
        }

        @Test
        void adjustAvailable_negativeUnderflowOrZeroDelta_throwsAdjustmentInvalid() {
            UUID skuId = UuidV7.generate();
            assertThat(catchThrowableOfType(InventoryException.class, () -> balanceService.adjustAvailable(skuId, 1L, 0L))
                    .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_ADJUSTMENT_INVALID);

            when(balanceRepository.findBySkuId(skuId))
                    .thenReturn(Optional.of(balance(skuId, InventoryItemStatus.ACTIVE, 5L, 0L, 1L)));
            assertThat(catchThrowableOfType(InventoryException.class, () -> balanceService.adjustAvailable(skuId, 1L, -6L))
                    .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_ADJUSTMENT_INVALID);
            verify(balanceRepository, never()).compareAndSetBalance(eq(skuId), anyLong(), anyLong(), anyLong());
        }

        @Test
        void applyBalanceMutation_overflowOrExceedsMax_throwsAdjustmentInvalid() {
            UUID skuId = UuidV7.generate();
            when(balanceRepository.findBySkuId(skuId))
                    .thenReturn(Optional.of(balance(skuId, InventoryItemStatus.ACTIVE, BalanceService.QTY_MAX_PER_SKU, 0L, 1L)));

            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 1L, Long.MAX_VALUE, 0L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_ADJUSTMENT_INVALID);
            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 1L, 1L, 0L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_ADJUSTMENT_INVALID);
        }

        @Test
        void applyBalanceMutation_negativeAvailableOrReserved_throwsStockInsufficient() {
            UUID skuId = UuidV7.generate();
            when(balanceRepository.findBySkuId(skuId))
                    .thenReturn(Optional.of(balance(skuId, InventoryItemStatus.ACTIVE, 5L, 2L, 1L)));

            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 1L, -6L, 6L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_STOCK_INSUFFICIENT);
            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 1L, 0L, -3L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_STOCK_INSUFFICIENT);
        }

        @Test
        void applyBalanceMutation_casZeroOrDeadlock_throwsConcurrencyConflict() {
            UUID skuId = UuidV7.generate();
            when(balanceRepository.findBySkuId(skuId))
                    .thenReturn(Optional.of(balance(skuId, InventoryItemStatus.ACTIVE, 10L, 0L, 2L)));
            when(balanceRepository.compareAndSetBalance(skuId, 2L, 8L, 2L)).thenReturn(0);

            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 2L, -2L, 2L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_CONCURRENCY_CONFLICT);

            doThrow(new DeadlockLoserDataAccessException("deadlock", new RuntimeException("1213")))
                    .when(balanceRepository).compareAndSetBalance(skuId, 2L, 8L, 2L);
            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 2L, -2L, 2L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_CONCURRENCY_CONFLICT);
        }

        @Test
        void applyBalanceMutation_lockOrQueryTimeout_throwsDependencyUnavailable() {
            UUID skuId = UuidV7.generate();
            when(balanceRepository.findBySkuId(skuId))
                    .thenReturn(Optional.of(balance(skuId, InventoryItemStatus.ACTIVE, 10L, 0L, 2L)));

            doThrow(new CannotAcquireLockException("lock timeout"))
                    .when(balanceRepository).compareAndSetBalance(skuId, 2L, 8L, 2L);
            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 2L, -2L, 2L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE);

            doThrow(new PessimisticLockingFailureException("pessimistic"))
                    .when(balanceRepository).compareAndSetBalance(skuId, 2L, 8L, 2L);
            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 2L, -2L, 2L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE);

            doThrow(new QueryTimeoutException("query timeout"))
                    .when(balanceRepository).compareAndSetBalance(skuId, 2L, 8L, 2L);
            assertThat(catchThrowableOfType(InventoryException.class,
                    () -> balanceService.applyBalanceMutation(skuId, 2L, -2L, 2L)).getErrorCode())
                    .isEqualTo(ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE);
        }
    }
}

