package com.taca.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.BalanceService;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.RecordMovementCommand;
import com.taca.inventory.movement.StockAdjustmentSource;
import com.taca.inventory.observability.metrics.InventoryMetrics;
import com.taca.inventory.outbox.OutboxEventType;
import com.taca.inventory.outbox.OutboxService;
import com.taca.inventory.reservation.dto.OutboxPayloads;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class ExpiryJobTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T12:00:00Z");

    private MySqlAdvisoryLock advisoryLock;
    private ReservationRepository reservationRepository;
    private BalanceRepository balanceRepository;
    private BalanceService balanceService;
    private MovementService movementService;
    private OutboxService outboxService;
    private TransactionTemplate transactionTemplate;
    private InventoryMetrics inventoryMetrics;
    private ExpiryProperties properties;
    private ExpiryJob expiryJob;

    @BeforeEach
    void setUp() {
        advisoryLock = mock(MySqlAdvisoryLock.class);
        reservationRepository = mock(ReservationRepository.class);
        balanceRepository = mock(BalanceRepository.class);
        balanceService = mock(BalanceService.class);
        movementService = mock(MovementService.class);
        outboxService = mock(OutboxService.class);
        transactionTemplate = mock(TransactionTemplate.class);
        inventoryMetrics = new InventoryMetrics(new SimpleMeterRegistry());
        properties = new ExpiryProperties(true, 500, 30_000L, "inventory:reservation-expiry", 0);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            TransactionCallback<Object> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });

        expiryJob = new ExpiryJob(
                advisoryLock,
                reservationRepository,
                balanceRepository,
                balanceService,
                movementService,
                outboxService,
                transactionTemplate,
                inventoryMetrics,
                properties,
                clock
        );
    }

    @Test
    void expireDueReservations_whenAdvisoryLockBusy_skipsSweep() {
        when(advisoryLock.withAdvisoryLock(eq("inventory:reservation-expiry"), eq(0), any(), any()))
                .thenAnswer(invocation -> {
                    Supplier<?> onBusy = invocation.getArgument(3);
                    return onBusy.get();
                });

        ExpirySweepResult result = expiryJob.expireDueReservations();

        assertThat(result).isEqualTo(new ExpirySweepResult(false, 0, 0, 0, 0));
        verifyNoInteractions(reservationRepository, balanceRepository, balanceService, movementService, outboxService);
    }

    @Test
    void expireDueReservations_whenNoDueReservations_returnsZeroCounts() {
        stubLockAcquired();
        when(reservationRepository.findExpiredReservationIds(FIXED_NOW, 500)).thenReturn(List.of());

        ExpirySweepResult result = expiryJob.expireDueReservations();

        assertThat(result).isEqualTo(new ExpirySweepResult(true, 0, 0, 0, 0));
        verify(reservationRepository, never()).findByIdForUpdate(any());
        verifyNoInteractions(balanceService, movementService, outboxService);
    }

    @Test
    void expireDueReservations_expiresMultiSkuReservationAtomically() {
        stubLockAcquired();
        UUID resId = UuidV7.generate();
        UUID orderIntentId = UuidV7.generate();
        UUID sku1 = UuidV7.generate();
        UUID sku2 = UuidV7.generate();
        Instant pastExpiry = FIXED_NOW.minus(5, ChronoUnit.MINUTES);

        when(reservationRepository.findExpiredReservationIds(FIXED_NOW, 500)).thenReturn(List.of(resId));
        when(reservationRepository.findByIdForUpdate(resId)).thenReturn(Optional.of(
                new StockReservation(
                        resId, orderIntentId, null, "idem-1",
                        ReservationStatus.RESERVED, pastExpiry,
                        null, null, null, null,
                        pastExpiry.minus(15, ChronoUnit.MINUTES), pastExpiry.minus(15, ChronoUnit.MINUTES)
                )
        ));
        when(reservationRepository.findItemsByReservationId(resId)).thenReturn(List.of(
                new StockReservationItem(UuidV7.generate(), resId, sku1, 3L, pastExpiry),
                new StockReservationItem(UuidV7.generate(), resId, sku2, 2L, pastExpiry)
        ));

        InventoryBalance bal1 = balance(sku1, 7L, 3L, 1L);
        InventoryBalance bal2 = balance(sku2, 8L, 2L, 4L);
        InventoryBalance updated1 = balance(sku1, 10L, 0L, 2L);
        InventoryBalance updated2 = balance(sku2, 10L, 0L, 5L);
        when(balanceRepository.findAllBySkuIds(List.of(sku1, sku2))).thenReturn(List.of(bal1, bal2));
        when(balanceService.releaseBalance(sku1, 1L, 3L)).thenReturn(updated1);
        when(balanceService.releaseBalance(sku2, 4L, 2L)).thenReturn(updated2);
        when(reservationRepository.updateStatusToExpired(resId, FIXED_NOW, FIXED_NOW)).thenReturn(1);

        ExpirySweepResult result = expiryJob.expireDueReservations();

        assertThat(result).isEqualTo(new ExpirySweepResult(true, 1, 1, 0, 0));

        ArgumentCaptor<RecordMovementCommand> movementCaptor = ArgumentCaptor.forClass(RecordMovementCommand.class);
        verify(movementService, times(2)).recordMovement(movementCaptor.capture());
        List<RecordMovementCommand> movements = movementCaptor.getAllValues();
        assertThat(movements).hasSize(2);
        assertThat(movements.get(0).reason()).isEqualTo(MovementReason.EXPIRE);
        assertThat(movements.get(0).source()).isEqualTo(StockAdjustmentSource.SYSTEM);
        assertThat(movements.get(0).deltaAvailable()).isEqualTo(3L);
        assertThat(movements.get(0).deltaReserved()).isEqualTo(-3L);
        assertThat(movements.get(1).deltaAvailable()).isEqualTo(2L);
        assertThat(movements.get(1).deltaReserved()).isEqualTo(-2L);

        verify(outboxService).enqueue(eq("INVENTORY_ITEM"), eq(sku1), eq(OutboxEventType.STOCK_SNAPSHOT_UPDATED), any());
        verify(outboxService).enqueue(eq("INVENTORY_ITEM"), eq(sku2), eq(OutboxEventType.STOCK_SNAPSHOT_UPDATED), any());
        ArgumentCaptor<OutboxPayloads.ReservationExpired> expiredCaptor =
                ArgumentCaptor.forClass(OutboxPayloads.ReservationExpired.class);
        verify(outboxService).enqueue(
                eq("RESERVATION"), eq(resId), eq(OutboxEventType.RESERVATION_EXPIRED), expiredCaptor.capture()
        );
        assertThat(expiredCaptor.getValue().reservationId()).isEqualTo(resId);
        assertThat(expiredCaptor.getValue().orderIntentId()).isEqualTo(orderIntentId);
        assertThat(expiredCaptor.getValue().status()).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(expiredCaptor.getValue().expiredAt()).isEqualTo(FIXED_NOW);
    }

    @Test
    void expireDueReservations_retriesOnBalanceCasConflict() {
        stubLockAcquired();
        UUID resId = UuidV7.generate();
        UUID orderIntentId = UuidV7.generate();
        UUID sku1 = UuidV7.generate();
        Instant pastExpiry = FIXED_NOW.minus(1, ChronoUnit.MINUTES);

        when(reservationRepository.findExpiredReservationIds(FIXED_NOW, 500)).thenReturn(List.of(resId));
        when(reservationRepository.findByIdForUpdate(resId)).thenReturn(Optional.of(
                new StockReservation(
                        resId, orderIntentId, null, "idem-retry",
                        ReservationStatus.RESERVED, pastExpiry,
                        null, null, null, null,
                        pastExpiry.minus(15, ChronoUnit.MINUTES), pastExpiry.minus(15, ChronoUnit.MINUTES)
                )
        ));
        when(reservationRepository.findItemsByReservationId(resId)).thenReturn(List.of(
                new StockReservationItem(UuidV7.generate(), resId, sku1, 2L, pastExpiry)
        ));

        InventoryBalance stale = balance(sku1, 8L, 2L, 1L);
        InventoryBalance fresh = balance(sku1, 8L, 2L, 2L);
        InventoryBalance updated = balance(sku1, 10L, 0L, 3L);

        when(balanceRepository.findAllBySkuIds(List.of(sku1))).thenReturn(List.of(stale));
        when(balanceService.releaseBalance(sku1, 1L, 2L))
                .thenThrow(new InventoryException(ErrorCode.INVENTORY_CONCURRENCY_CONFLICT, "stale"));
        when(balanceRepository.findBySkuId(sku1)).thenReturn(Optional.of(fresh));
        when(balanceService.releaseBalance(sku1, 2L, 2L)).thenReturn(updated);
        when(reservationRepository.updateStatusToExpired(resId, FIXED_NOW, FIXED_NOW)).thenReturn(1);

        ExpirySweepResult result = expiryJob.expireDueReservations();

        assertThat(result).isEqualTo(new ExpirySweepResult(true, 1, 1, 0, 0));
        verify(balanceService).releaseBalance(sku1, 1L, 2L);
        verify(balanceService).releaseBalance(sku1, 2L, 2L);
    }

    @Test
    void expireDueReservations_skipsAlreadyCommittedOrNotYetExpired() {
        stubLockAcquired();
        UUID committedId = UuidV7.generate();
        UUID futureId = UuidV7.generate();

        when(reservationRepository.findExpiredReservationIds(FIXED_NOW, 500))
                .thenReturn(List.of(committedId, futureId));
        when(reservationRepository.findByIdForUpdate(committedId)).thenReturn(Optional.of(
                new StockReservation(
                        committedId, UuidV7.generate(), UuidV7.generate(), "idem-c",
                        ReservationStatus.COMMITTED, FIXED_NOW.minus(1, ChronoUnit.MINUTES),
                        FIXED_NOW.minus(2, ChronoUnit.MINUTES), null, null, null,
                        FIXED_NOW.minus(10, ChronoUnit.MINUTES), FIXED_NOW.minus(2, ChronoUnit.MINUTES)
                )
        ));
        when(reservationRepository.findByIdForUpdate(futureId)).thenReturn(Optional.of(
                new StockReservation(
                        futureId, UuidV7.generate(), null, "idem-f",
                        ReservationStatus.RESERVED, FIXED_NOW.plus(5, ChronoUnit.MINUTES),
                        null, null, null, null,
                        FIXED_NOW.minus(10, ChronoUnit.MINUTES), FIXED_NOW.minus(10, ChronoUnit.MINUTES)
                )
        ));

        ExpirySweepResult result = expiryJob.expireDueReservations();

        assertThat(result).isEqualTo(new ExpirySweepResult(true, 2, 0, 2, 0));
        verifyNoInteractions(balanceService, movementService, outboxService);
    }

    @Test
    void expireDueReservations_isolatesPerReservationFailures() {
        stubLockAcquired();
        UUID badId = UuidV7.generate();
        UUID goodId = UuidV7.generate();
        UUID sku1 = UuidV7.generate();
        Instant pastExpiry = FIXED_NOW.minus(2, ChronoUnit.MINUTES);

        when(reservationRepository.findExpiredReservationIds(FIXED_NOW, 500))
                .thenReturn(List.of(badId, goodId));

        when(reservationRepository.findByIdForUpdate(badId)).thenReturn(Optional.of(
                new StockReservation(
                        badId, UuidV7.generate(), null, "idem-bad",
                        ReservationStatus.RESERVED, pastExpiry,
                        null, null, null, null,
                        pastExpiry.minus(10, ChronoUnit.MINUTES), pastExpiry.minus(10, ChronoUnit.MINUTES)
                )
        ));
        when(reservationRepository.findItemsByReservationId(badId)).thenReturn(List.of(
                new StockReservationItem(UuidV7.generate(), badId, UuidV7.generate(), 1L, pastExpiry)
        ));
        when(balanceRepository.findAllBySkuIds(any()))
                .thenReturn(List.of())
                .thenReturn(List.of(balance(sku1, 5L, 4L, 1L)));

        when(reservationRepository.findByIdForUpdate(goodId)).thenReturn(Optional.of(
                new StockReservation(
                        goodId, UuidV7.generate(), null, "idem-good",
                        ReservationStatus.RESERVED, pastExpiry,
                        null, null, null, null,
                        pastExpiry.minus(10, ChronoUnit.MINUTES), pastExpiry.minus(10, ChronoUnit.MINUTES)
                )
        ));
        when(reservationRepository.findItemsByReservationId(goodId)).thenReturn(List.of(
                new StockReservationItem(UuidV7.generate(), goodId, sku1, 4L, pastExpiry)
        ));
        when(balanceService.releaseBalance(sku1, 1L, 4L)).thenReturn(balance(sku1, 9L, 0L, 2L));
        when(reservationRepository.updateStatusToExpired(goodId, FIXED_NOW, FIXED_NOW)).thenReturn(1);

        ExpirySweepResult result = expiryJob.expireDueReservations();

        assertThat(result).isEqualTo(new ExpirySweepResult(true, 2, 1, 0, 1));
    }

    private void stubLockAcquired() {
        when(advisoryLock.withAdvisoryLock(anyString(), anyInt(), any(), any()))
                .thenAnswer(invocation -> {
                    Supplier<?> action = invocation.getArgument(2);
                    return action.get();
                });
    }

    private static InventoryBalance balance(UUID skuId, long available, long reserved, long version) {
        return new InventoryBalance(
                UuidV7.generate(),
                skuId,
                UuidV7.generate(),
                UuidV7.generate(),
                "SKU-" + skuId.toString().substring(0, 8),
                InventoryItemStatus.ACTIVE,
                available,
                reserved,
                version,
                1L,
                FIXED_NOW.minus(1, ChronoUnit.HOURS),
                FIXED_NOW.minus(1, ChronoUnit.HOURS)
        );
    }
}