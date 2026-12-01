package com.taca.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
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
import com.taca.inventory.idempotency.IdempotencyService;
import com.taca.inventory.idempotency.IdempotencyService.CachedResponse;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.RecordMovementCommand;
import com.taca.inventory.outbox.OutboxEventType;
import com.taca.inventory.outbox.OutboxService;
import com.taca.inventory.reservation.dto.CommitReservationRequest;
import com.taca.inventory.reservation.dto.CommitReservationResponse;
import com.taca.inventory.reservation.dto.ReleaseReservationRequest;
import com.taca.inventory.reservation.dto.ReleaseReservationResponse;
import com.taca.inventory.reservation.dto.ReserveItemRequest;
import com.taca.inventory.reservation.dto.ReserveRequest;
import com.taca.inventory.reservation.dto.ReserveResponse;
import com.taca.inventory.reservation.dto.ReservedItemResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
class ReservationServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant EXPIRES_AT = NOW.plus(Duration.ofMinutes(15));
    private static final String IDEM_KEY = "idem-key-1";
    private static final String CALLER_SCOPE = "internal:service";

    @Mock private ReservationRepository reservationRepository;
    @Mock private BalanceRepository balanceRepository;
    @Mock private BalanceService balanceService;
    @Mock private MovementService movementService;
    @Mock private IdempotencyService idempotencyService;
    @Mock private OutboxService outboxService;
    @Mock private TransactionStatus txStatus;

    private ObjectMapper objectMapper;
    private ReservationService service;

    @BeforeEach
    void setUp() {
        objectMapper = JsonMapper.builder().build();
        TransactionTemplate txTemplate = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(txStatus);
            }
        };
        service = new ReservationService(
                reservationRepository, balanceRepository, balanceService,
                movementService, idempotencyService, outboxService,
                txTemplate, objectMapper, Clock.fixed(NOW, ZoneOffset.UTC)
        );
    }

    private InventoryBalance bal(UUID skuId, InventoryItemStatus status, long avail, long res, long ver) {
        return new InventoryBalance(
                UuidV7.generate(), skuId, UuidV7.generate(), UuidV7.generate(),
                "SKU-1", status, avail, res, ver, 1L, NOW, NOW
        );
    }

    @Test
    void reserve_sortsSkuIdsByUnsignedBinary16OrderBeforeReservingBalance() {
        UUID highUnsigned = UUID.fromString("80000000-0000-0000-0000-000000000001");
        UUID lowUnsigned = UUID.fromString("00000000-0000-0000-0000-000000000002");
        var request = new ReserveRequest(
                UuidV7.generate(), EXPIRES_AT,
                List.of(new ReserveItemRequest(highUnsigned, 2), new ReserveItemRequest(lowUnsigned, 5))
        );

        when(idempotencyService.validateKey(IDEM_KEY)).thenReturn(IDEM_KEY);
        when(idempotencyService.computeRequestHash(any())).thenReturn("hash-1");
        when(idempotencyService.checkOrEvictExpired(IDEM_KEY, "RESERVATION_CREATE", CALLER_SCOPE, "hash-1", NOW))
                .thenReturn(Optional.empty());

        when(balanceRepository.findAllBySkuIds(List.of(lowUnsigned, highUnsigned))).thenReturn(List.of(
                bal(lowUnsigned, InventoryItemStatus.ACTIVE, 100L, 0L, 1L),
                bal(highUnsigned, InventoryItemStatus.ACTIVE, 50L, 0L, 3L)
        ));
        when(balanceService.reserveBalance(lowUnsigned, 1L, 5L))
                .thenReturn(bal(lowUnsigned, InventoryItemStatus.ACTIVE, 95L, 5L, 2L));
        when(balanceService.reserveBalance(highUnsigned, 3L, 2L))
                .thenReturn(bal(highUnsigned, InventoryItemStatus.ACTIVE, 48L, 2L, 4L));

        ReserveResponse response = service.reserve(IDEM_KEY, CALLER_SCOPE, request);

        InOrder order = inOrder(balanceService);
        order.verify(balanceService).reserveBalance(lowUnsigned, 1L, 5L);
        order.verify(balanceService).reserveBalance(highUnsigned, 3L, 2L);

        assertThat(response.status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(response.items()).hasSize(2);
        verify(outboxService).enqueue(eq("RESERVATION"), eq(response.reservationId()), eq(OutboxEventType.RESERVATION_CREATED), any());
    }

    @Test
    void reserve_validationAndDisabledSkuAndIdempotentReplay() {
        UUID sku = UuidV7.generate();
        when(idempotencyService.validateKey(IDEM_KEY)).thenReturn(IDEM_KEY);

        // Duplicate SKU
        assertThat(catchThrowableOfType(InventoryException.class, () -> service.reserve(
                IDEM_KEY, CALLER_SCOPE,
                new ReserveRequest(UuidV7.generate(), EXPIRES_AT, List.of(new ReserveItemRequest(sku, 1), new ReserveItemRequest(sku, 2)))
        )).getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        // >100 items
        List<ReserveItemRequest> over100 = IntStream.range(0, 101).mapToObj(i -> new ReserveItemRequest(UuidV7.generate(), 1)).toList();
        assertThat(catchThrowableOfType(InventoryException.class, () -> service.reserve(
                IDEM_KEY, CALLER_SCOPE, new ReserveRequest(UuidV7.generate(), EXPIRES_AT, over100)
        )).getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        // ExpiresAt <= now
        assertThat(catchThrowableOfType(InventoryException.class, () -> service.reserve(
                IDEM_KEY, CALLER_SCOPE, new ReserveRequest(UuidV7.generate(), NOW, List.of(new ReserveItemRequest(sku, 1)))
        )).getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        // Disabled SKU
        when(idempotencyService.computeRequestHash(any())).thenReturn("hash-1");
        when(idempotencyService.checkOrEvictExpired(IDEM_KEY, "RESERVATION_CREATE", CALLER_SCOPE, "hash-1", NOW))
                .thenReturn(Optional.empty());
        when(balanceRepository.findAllBySkuIds(List.of(sku)))
                .thenReturn(List.of(bal(sku, InventoryItemStatus.DISABLED, 10L, 0L, 1L)));
        assertThat(catchThrowableOfType(InventoryException.class, () -> service.reserve(
                IDEM_KEY, CALLER_SCOPE, new ReserveRequest(UuidV7.generate(), EXPIRES_AT, List.of(new ReserveItemRequest(sku, 1)))
        )).getErrorCode()).isEqualTo(ErrorCode.INVENTORY_SKU_DISABLED);

        // Idempotent replay
        UUID resId = UuidV7.generate();
        String cachedJson = objectMapper.writeValueAsString(
                new ReserveResponse(resId, ReservationStatus.RESERVED, EXPIRES_AT, List.of(new ReservedItemResponse(sku, 1L, 9L)))
        );
        when(idempotencyService.checkOrEvictExpired(IDEM_KEY, "RESERVATION_CREATE", CALLER_SCOPE, "hash-1", NOW))
                .thenReturn(Optional.of(new CachedResponse(201, cachedJson)));

        ReserveResponse replay = service.reserve(
                IDEM_KEY, CALLER_SCOPE, new ReserveRequest(UuidV7.generate(), EXPIRES_AT, List.of(new ReserveItemRequest(sku, 1)))
        );
        assertThat(replay.reservationId()).isEqualTo(resId);
        verifyNoInteractions(balanceService, movementService);
    }

    @Test
    void commitAndRelease_enforceStateMachineAndReleaseFromCommitted() {
        UUID resId = UuidV7.generate();
        UUID skuId = UuidV7.generate();
        UUID orderId = UuidV7.generate();

        // COMMITTED same orderId -> idempotent
        StockReservation committed = new StockReservation(
                resId, UuidV7.generate(), orderId, IDEM_KEY, ReservationStatus.COMMITTED,
                EXPIRES_AT, NOW.minusSeconds(10), null, null, null, NOW.minusSeconds(60), NOW.minusSeconds(10)
        );
        when(reservationRepository.findByIdForUpdate(resId)).thenReturn(Optional.of(committed));
        CommitReservationResponse idemCommit = service.commit(resId, null, CALLER_SCOPE, new CommitReservationRequest(orderId, null));
        assertThat(idemCommit.status()).isEqualTo(ReservationStatus.COMMITTED);
        verifyNoInteractions(balanceService, movementService);

        // COMMITTED different orderId -> STATE_INVALID
        assertThat(catchThrowableOfType(InventoryException.class,
                () -> service.commit(resId, null, CALLER_SCOPE, new CommitReservationRequest(UuidV7.generate(), null)))
                .getErrorCode()).isEqualTo(ErrorCode.INVENTORY_RESERVATION_STATE_INVALID);

        // RELEASE on COMMITTED -> releaseCommittedBalance + RELEASE_COMMITTED movement
        when(reservationRepository.findItemsByReservationId(resId))
                .thenReturn(List.of(new StockReservationItem(UuidV7.generate(), resId, skuId, 4L, NOW)));
        when(balanceRepository.findAllBySkuIds(List.of(skuId)))
                .thenReturn(List.of(bal(skuId, InventoryItemStatus.ACTIVE, 6L, 0L, 2L)));
        when(balanceService.releaseCommittedBalance(skuId, 2L, 4L))
                .thenReturn(bal(skuId, InventoryItemStatus.ACTIVE, 10L, 0L, 3L));
        when(reservationRepository.updateStatusToReleased(resId, "VNPAY_CANCEL", NOW, NOW)).thenReturn(1);

        ReleaseReservationResponse relCommitted = service.release(resId, null, CALLER_SCOPE, new ReleaseReservationRequest("VNPAY_CANCEL"));
        assertThat(relCommitted.status()).isEqualTo(ReservationStatus.RELEASED);

        ArgumentCaptor<RecordMovementCommand> movCaptor = ArgumentCaptor.forClass(RecordMovementCommand.class);
        verify(movementService).recordMovement(movCaptor.capture());
        assertThat(movCaptor.getValue().reason()).isEqualTo(MovementReason.RELEASE_COMMITTED);
        assertThat(movCaptor.getValue().deltaAvailable()).isEqualTo(4L);
        assertThat(movCaptor.getValue().deltaReserved()).isZero();
    }
}
