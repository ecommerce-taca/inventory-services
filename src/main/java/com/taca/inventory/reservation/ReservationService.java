package com.taca.inventory.reservation;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.BalanceService;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidBinaryCodec;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.idempotency.IdempotencyService;
import com.taca.inventory.idempotency.IdempotencyService.CachedResponse;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.RecordMovementCommand;
import com.taca.inventory.movement.StockAdjustmentSource;
import com.taca.inventory.outbox.OutboxEventType;
import com.taca.inventory.outbox.OutboxService;
import com.taca.inventory.reservation.dto.CommitReservationRequest;
import com.taca.inventory.reservation.dto.CommitReservationResponse;
import com.taca.inventory.reservation.dto.OutboxPayloads;
import com.taca.inventory.reservation.dto.ReleaseReservationRequest;
import com.taca.inventory.reservation.dto.ReleaseReservationResponse;
import com.taca.inventory.reservation.dto.ReserveItemRequest;
import com.taca.inventory.reservation.dto.ReserveRequest;
import com.taca.inventory.reservation.dto.ReserveResponse;
import com.taca.inventory.reservation.dto.ReservedItemResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class ReservationService {

    public static final Duration DEFAULT_TTL = Duration.ofMinutes(15);
    public static final Duration MAX_TTL = Duration.ofHours(24);
    public static final int MAX_ITEMS = 100;
    public static final int MAX_REASON_LENGTH = 255;
    private static final int MAX_CONCURRENCY_ATTEMPTS = 12;

    private static final String OP_RESERVE = "RESERVATION_CREATE";
    private static final String OP_COMMIT = "RESERVATION_COMMIT";
    private static final String OP_RELEASE = "RESERVATION_RELEASE";
    private static final String AGG_RESERVATION = "RESERVATION";
    private static final String AGG_INVENTORY_ITEM = "INVENTORY_ITEM";

    private final ReservationRepository reservationRepository;
    private final BalanceRepository balanceRepository;
    private final BalanceService balanceService;
    private final MovementService movementService;
    private final IdempotencyService idempotencyService;
    private final OutboxService outboxService;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public ReservationService(
            ReservationRepository reservationRepository,
            BalanceRepository balanceRepository,
            BalanceService balanceService,
            MovementService movementService,
            IdempotencyService idempotencyService,
            OutboxService outboxService,
            PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper
    ) {
        this(
                reservationRepository,
                balanceRepository,
                balanceService,
                movementService,
                idempotencyService,
                outboxService,
                new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager must not be null")),
                objectMapper,
                Clock.systemUTC()
        );
    }

    public ReservationService(
            ReservationRepository reservationRepository,
            BalanceRepository balanceRepository,
            BalanceService balanceService,
            MovementService movementService,
            IdempotencyService idempotencyService,
            OutboxService outboxService,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.reservationRepository = Objects.requireNonNull(reservationRepository, "reservationRepository must not be null");
        this.balanceRepository = Objects.requireNonNull(balanceRepository, "balanceRepository must not be null");
        this.balanceService = Objects.requireNonNull(balanceService, "balanceService must not be null");
        this.movementService = Objects.requireNonNull(movementService, "movementService must not be null");
        this.idempotencyService = Objects.requireNonNull(idempotencyService, "idempotencyService must not be null");
        this.outboxService = Objects.requireNonNull(outboxService, "outboxService must not be null");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ReserveResponse reserve(String idempotencyKey, String callerScope, ReserveRequest request) {
        String validKey = idempotencyService.validateKey(idempotencyKey);
        if (request == null || request.orderIntentId() == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "order_intent_id is required");
        }
        if (request.items() == null || request.items().isEmpty() || request.items().size() > MAX_ITEMS) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "items must contain between 1 and " + MAX_ITEMS + " entries"
            );
        }

        Instant validationNow = clock.instant();
        if (request.expiresAt() != null) {
            if (!request.expiresAt().isAfter(validationNow)
                    || request.expiresAt().isAfter(validationNow.plus(MAX_TTL))) {
                throw new InventoryException(
                        ErrorCode.INVENTORY_INVALID_INPUT,
                        "expires_at must be in the future and within 24 hours"
                );
            }
        }

        Set<UUID> seenSkuIds = new HashSet<>(request.items().size());
        List<ReserveItemRequest> sortedItems = new ArrayList<>(request.items().size());
        for (ReserveItemRequest item : request.items()) {
            if (item == null || item.skuId() == null) {
                throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "sku_id is required for every item");
            }
            if (item.quantity() < 1L || item.quantity() > BalanceService.QTY_MAX_PER_SKU) {
                throw new InventoryException(
                        ErrorCode.INVENTORY_INVALID_INPUT,
                        "quantity must be between 1 and " + BalanceService.QTY_MAX_PER_SKU
                );
            }
            if (!seenSkuIds.add(item.skuId())) {
                throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "Duplicate sku_id in reservation request");
            }
            sortedItems.add(item);
        }

        sortedItems.sort(Comparator.comparing(
                item -> UuidBinaryCodec.toBytes(item.skuId()),
                Arrays::compareUnsigned
        ));

        ReserveRequest canonicalRequest = new ReserveRequest(
                request.orderIntentId(),
                request.expiresAt(),
                sortedItems
        );
        String requestHash = idempotencyService.computeRequestHash(canonicalRequest);

        for (int attempt = 1; attempt <= MAX_CONCURRENCY_ATTEMPTS; attempt++) {
            try {
                return transactionTemplate.execute(status ->
                        reserveInTx(validKey, callerScope, request, sortedItems, requestHash)
                );
            } catch (DuplicateKeyException ex) {
                Optional<CachedResponse> replay = idempotencyService.resolveDuplicateKeyConflict(
                        validKey, OP_RESERVE, callerScope, requestHash, clock.instant()
                );
                if (replay.isPresent()) {
                    return objectMapper.readValue(replay.get().responseSnapshot(), ReserveResponse.class);
                }
                throw new InventoryException(
                        ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                        "Concurrent reservation conflict"
                );
            } catch (InventoryException ex) {
                if (((ex.getErrorCode() == ErrorCode.INVENTORY_CONCURRENCY_CONFLICT || ex.getErrorCode() == ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE) || ex.getErrorCode() == ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE) && attempt < MAX_CONCURRENCY_ATTEMPTS) {
                    backoffJitter();
                    continue;
                }
                throw ex;
            } catch (CannotAcquireLockException ex) {
                if (attempt < MAX_CONCURRENCY_ATTEMPTS) {
                    backoffJitter();
                    continue;
                }
                throw new InventoryException(
                        ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE,
                        "Database lock unavailable during reservation"
                );
            }
        }
        throw new InventoryException(ErrorCode.INVENTORY_CONCURRENCY_CONFLICT, "Reservation failed due to contention");
    }

    private ReserveResponse reserveInTx(
            String idempotencyKey,
            String callerScope,
            ReserveRequest request,
            List<ReserveItemRequest> sortedItems,
            String requestHash
    ) {
        Instant now = clock.instant();
        Optional<CachedResponse> cached = idempotencyService.checkOrEvictExpired(
                idempotencyKey, OP_RESERVE, callerScope, requestHash, now
        );
        if (cached.isPresent()) {
            return objectMapper.readValue(cached.get().responseSnapshot(), ReserveResponse.class);
        }

        List<UUID> sortedSkuIds = sortedItems.stream().map(ReserveItemRequest::skuId).toList();
        List<InventoryBalance> balances = balanceRepository.findAllBySkuIds(sortedSkuIds);
        Map<UUID, InventoryBalance> balanceBySku = new HashMap<>(balances.size());
        for (InventoryBalance balance : balances) {
            balanceBySku.put(balance.skuId(), balance);
        }

        for (ReserveItemRequest item : sortedItems) {
            InventoryBalance balance = balanceBySku.get(item.skuId());
            if (balance == null) {
                throw new InventoryException(ErrorCode.INVENTORY_SKU_NOT_FOUND, "SKU not found: " + item.skuId());
            }
            if (balance.status() != InventoryItemStatus.ACTIVE) {
                throw new InventoryException(ErrorCode.INVENTORY_SKU_DISABLED, "SKU is not active: " + item.skuId());
            }
            if (balance.qtyAvailable() < item.quantity()) {
                throw new InventoryException(
                        ErrorCode.INVENTORY_STOCK_INSUFFICIENT,
                        "Insufficient available stock for SKU: " + item.skuId()
                );
            }
        }

        UUID reservationId = UuidV7.generate();
        Instant expiresAt = request.expiresAt() != null ? request.expiresAt() : now.plus(DEFAULT_TTL);

        StockReservation reservation = new StockReservation(
                reservationId,
                request.orderIntentId(),
                null,
                idempotencyKey,
                ReservationStatus.RESERVED,
                expiresAt,
                null,
                null,
                null,
                null,
                now,
                now
        );
        reservationRepository.insertReservation(reservation);

        List<StockReservationItem> reservationItems = new ArrayList<>(sortedItems.size());
        List<ReservedItemResponse> responseItems = new ArrayList<>(sortedItems.size());
        List<OutboxPayloads.ReservationItemPayload> eventItems = new ArrayList<>(sortedItems.size());

        for (ReserveItemRequest item : sortedItems) {
            InventoryBalance currentBalance = balanceBySku.get(item.skuId());
            InventoryBalance updatedBalance = balanceService.reserveBalance(
                    item.skuId(),
                    currentBalance.version(),
                    item.quantity()
            );

            reservationItems.add(new StockReservationItem(
                    UuidV7.generate(),
                    reservationId,
                    item.skuId(),
                    item.quantity(),
                    now
            ));

            movementService.recordMovement(new RecordMovementCommand(
                    null,
                    item.skuId(),
                    reservationId,
                    request.orderIntentId(),
                    -item.quantity(),
                    item.quantity(),
                    MovementReason.RESERVE,
                    StockAdjustmentSource.SYSTEM,
                    null,
                    reservationId.toString(),
                    now
            ));

            outboxService.enqueue(
                    AGG_INVENTORY_ITEM,
                    item.skuId(),
                    OutboxEventType.STOCK_SNAPSHOT_UPDATED,
                    OutboxPayloads.StockSnapshotUpdated.from(updatedBalance, now)
            );

            responseItems.add(new ReservedItemResponse(
                    item.skuId(),
                    item.quantity(),
                    updatedBalance.qtyAvailable()
            ));
            eventItems.add(new OutboxPayloads.ReservationItemPayload(item.skuId(), item.quantity()));
        }

        reservationRepository.insertItems(reservationItems);

        outboxService.enqueue(
                AGG_RESERVATION,
                reservationId,
                OutboxEventType.RESERVATION_CREATED,
                new OutboxPayloads.ReservationCreated(
                        reservationId,
                        request.orderIntentId(),
                        ReservationStatus.RESERVED,
                        expiresAt,
                        eventItems,
                        now
                )
        );

        ReserveResponse response = new ReserveResponse(
                reservationId,
                ReservationStatus.RESERVED,
                expiresAt,
                List.copyOf(responseItems)
        );
        String snapshotJson = objectMapper.writeValueAsString(response);
        idempotencyService.saveCompleted(
                idempotencyKey, OP_RESERVE, callerScope, requestHash, 201, snapshotJson, now
        );
        return response;
    }

    public CommitReservationResponse commit(
            UUID reservationId,
            String idempotencyKey,
            String callerScope,
            CommitReservationRequest request
    ) {
        if (reservationId == null || request == null || request.orderId() == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "reservationId and order_id are required");
        }
        if (request.reason() != null && request.reason().length() > MAX_REASON_LENGTH) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "reason must not exceed " + MAX_REASON_LENGTH + " characters"
            );
        }
        String validKey = idempotencyKey != null ? idempotencyService.validateKey(idempotencyKey) : null;
        String requestHash = validKey != null
                ? idempotencyService.computeRequestHash(Map.of(
                        "reservation_id", reservationId,
                        "order_id", request.orderId(),
                        "reason", request.reason() != null ? request.reason() : ""
                ))
                : null;

        for (int attempt = 1; attempt <= MAX_CONCURRENCY_ATTEMPTS; attempt++) {
            try {
                return transactionTemplate.execute(status ->
                        commitInTx(reservationId, validKey, callerScope, request, requestHash)
                );
            } catch (DuplicateKeyException ex) {
                if (validKey != null) {
                    Optional<CachedResponse> replay = idempotencyService.resolveDuplicateKeyConflict(
                            validKey, OP_COMMIT, callerScope, requestHash, clock.instant()
                    );
                    if (replay.isPresent()) {
                        return objectMapper.readValue(replay.get().responseSnapshot(), CommitReservationResponse.class);
                    }
                }
                throw new InventoryException(ErrorCode.INVENTORY_CONCURRENCY_CONFLICT, "Concurrent commit conflict");
            } catch (InventoryException ex) {
                if (((ex.getErrorCode() == ErrorCode.INVENTORY_CONCURRENCY_CONFLICT || ex.getErrorCode() == ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE) || ex.getErrorCode() == ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE) && attempt < MAX_CONCURRENCY_ATTEMPTS) {
                    backoffJitter();
                    continue;
                }
                throw ex;
            }
        }
        throw new InventoryException(ErrorCode.INVENTORY_CONCURRENCY_CONFLICT, "Commit failed due to contention");
    }

    private CommitReservationResponse commitInTx(
            UUID reservationId,
            String validKey,
            String callerScope,
            CommitReservationRequest request,
            String requestHash
    ) {
        Instant now = clock.instant();
        if (validKey != null) {
            Optional<CachedResponse> cached = idempotencyService.checkOrEvictExpired(
                    validKey, OP_COMMIT, callerScope, requestHash, now
            );
            if (cached.isPresent()) {
                return objectMapper.readValue(cached.get().responseSnapshot(), CommitReservationResponse.class);
            }
        }

        StockReservation res = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new InventoryException(
                        ErrorCode.INVENTORY_RESERVATION_NOT_FOUND,
                        "Reservation not found: " + reservationId
                ));

        if (res.status() == ReservationStatus.COMMITTED) {
            if (request.orderId().equals(res.orderId())) {
                CommitReservationResponse response = new CommitReservationResponse(
                        res.id(), ReservationStatus.COMMITTED, res.orderId(), res.committedAt()
                );
                if (validKey != null) {
                    idempotencyService.saveCompleted(
                            validKey, OP_COMMIT, callerScope, requestHash, 200,
                            objectMapper.writeValueAsString(response), now
                    );
                }
                return response;
            }
            throw new InventoryException(
                    ErrorCode.INVENTORY_RESERVATION_STATE_INVALID,
                    "Reservation already committed to a different order"
            );
        }

        if (res.status() == ReservationStatus.RELEASED) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_RESERVATION_STATE_INVALID,
                    "Cannot commit a released reservation"
            );
        }

        if (res.status() == ReservationStatus.EXPIRED || !res.expiresAt().isAfter(now)) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_RESERVATION_EXPIRED,
                    "Cannot commit an expired reservation"
            );
        }

        List<StockReservationItem> items = reservationRepository.findItemsByReservationId(reservationId);
        Map<UUID, InventoryBalance> balanceBySku = loadBalancesMap(items);

        for (StockReservationItem item : items) {
            InventoryBalance current = requireBalance(balanceBySku, item.skuId());
            InventoryBalance updated = balanceService.commitBalance(
                    item.skuId(), current.version(), item.quantity()
            );
            movementService.recordMovement(new RecordMovementCommand(
                    null,
                    item.skuId(),
                    reservationId,
                    res.orderIntentId(),
                    0L,
                    -item.quantity(),
                    MovementReason.COMMIT,
                    StockAdjustmentSource.SYSTEM,
                    null,
                    request.orderId().toString(),
                    now
            ));
            outboxService.enqueue(
                    AGG_INVENTORY_ITEM,
                    item.skuId(),
                    OutboxEventType.STOCK_SNAPSHOT_UPDATED,
                    OutboxPayloads.StockSnapshotUpdated.from(updated, now)
            );
        }

        int updatedRows = reservationRepository.updateStatusToCommitted(
                reservationId, request.orderId(), now, now
        );
        if (updatedRows == 0) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                    "Reservation state changed concurrently during commit"
            );
        }

        outboxService.enqueue(
                AGG_RESERVATION,
                reservationId,
                OutboxEventType.RESERVATION_COMMITTED,
                new OutboxPayloads.ReservationCommitted(
                        reservationId,
                        res.orderIntentId(),
                        request.orderId(),
                        ReservationStatus.COMMITTED,
                        request.reason(),
                        now
                )
        );

        CommitReservationResponse response = new CommitReservationResponse(
                reservationId, ReservationStatus.COMMITTED, request.orderId(), now
        );
        if (validKey != null) {
            idempotencyService.saveCompleted(
                    validKey, OP_COMMIT, callerScope, requestHash, 200,
                    objectMapper.writeValueAsString(response), now
            );
        }
        return response;
    }

    public ReleaseReservationResponse release(
            UUID reservationId,
            String idempotencyKey,
            String callerScope,
            ReleaseReservationRequest request
    ) {
        if (reservationId == null || request == null || request.reason() == null || request.reason().isBlank()) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "reservationId and reason are required");
        }
        String trimmedReason = request.reason().trim();
        if (trimmedReason.length() > MAX_REASON_LENGTH) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "reason must not exceed " + MAX_REASON_LENGTH + " characters"
            );
        }
        String validKey = idempotencyKey != null ? idempotencyService.validateKey(idempotencyKey) : null;
        String requestHash = validKey != null
                ? idempotencyService.computeRequestHash(Map.of(
                        "reservation_id", reservationId,
                        "reason", trimmedReason
                ))
                : null;

        for (int attempt = 1; attempt <= MAX_CONCURRENCY_ATTEMPTS; attempt++) {
            try {
                return transactionTemplate.execute(status ->
                        releaseInTx(reservationId, validKey, callerScope, trimmedReason, requestHash)
                );
            } catch (DuplicateKeyException ex) {
                if (validKey != null) {
                    Optional<CachedResponse> replay = idempotencyService.resolveDuplicateKeyConflict(
                            validKey, OP_RELEASE, callerScope, requestHash, clock.instant()
                    );
                    if (replay.isPresent()) {
                        return objectMapper.readValue(replay.get().responseSnapshot(), ReleaseReservationResponse.class);
                    }
                }
                throw new InventoryException(ErrorCode.INVENTORY_CONCURRENCY_CONFLICT, "Concurrent release conflict");
            } catch (InventoryException ex) {
                if (((ex.getErrorCode() == ErrorCode.INVENTORY_CONCURRENCY_CONFLICT || ex.getErrorCode() == ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE) || ex.getErrorCode() == ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE) && attempt < MAX_CONCURRENCY_ATTEMPTS) {
                    backoffJitter();
                    continue;
                }
                throw ex;
            }
        }
        throw new InventoryException(ErrorCode.INVENTORY_CONCURRENCY_CONFLICT, "Release failed due to contention");
    }

    private ReleaseReservationResponse releaseInTx(
            UUID reservationId,
            String validKey,
            String callerScope,
            String reason,
            String requestHash
    ) {
        Instant now = clock.instant();
        if (validKey != null) {
            Optional<CachedResponse> cached = idempotencyService.checkOrEvictExpired(
                    validKey, OP_RELEASE, callerScope, requestHash, now
            );
            if (cached.isPresent()) {
                return objectMapper.readValue(cached.get().responseSnapshot(), ReleaseReservationResponse.class);
            }
        }

        StockReservation res = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new InventoryException(
                        ErrorCode.INVENTORY_RESERVATION_NOT_FOUND,
                        "Reservation not found: " + reservationId
                ));

        if (res.status() == ReservationStatus.RELEASED) {
            ReleaseReservationResponse response = new ReleaseReservationResponse(
                    res.id(), ReservationStatus.RELEASED, res.releaseReason(), res.releasedAt()
            );
            if (validKey != null) {
                idempotencyService.saveCompleted(
                        validKey, OP_RELEASE, callerScope, requestHash, 200,
                        objectMapper.writeValueAsString(response), now
                );
            }
            return response;
        }

        if (res.status() == ReservationStatus.EXPIRED
                || (res.status() == ReservationStatus.RESERVED && !res.expiresAt().isAfter(now))) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_RESERVATION_EXPIRED,
                    "Cannot release an expired reservation"
            );
        }

        List<StockReservationItem> items = reservationRepository.findItemsByReservationId(reservationId);
        Map<UUID, InventoryBalance> balanceBySku = loadBalancesMap(items);
        boolean fromCommitted = res.status() == ReservationStatus.COMMITTED;

        for (StockReservationItem item : items) {
            InventoryBalance current = requireBalance(balanceBySku, item.skuId());
            InventoryBalance updated = fromCommitted
                    ? balanceService.releaseCommittedBalance(item.skuId(), current.version(), item.quantity())
                    : balanceService.releaseBalance(item.skuId(), current.version(), item.quantity());

            movementService.recordMovement(new RecordMovementCommand(
                    null,
                    item.skuId(),
                    reservationId,
                    res.orderIntentId(),
                    item.quantity(),
                    fromCommitted ? 0L : -item.quantity(),
                    fromCommitted ? MovementReason.RELEASE_COMMITTED : MovementReason.RELEASE,
                    StockAdjustmentSource.SYSTEM,
                    null,
                    reservationId.toString(),
                    now
            ));

            outboxService.enqueue(
                    AGG_INVENTORY_ITEM,
                    item.skuId(),
                    OutboxEventType.STOCK_SNAPSHOT_UPDATED,
                    OutboxPayloads.StockSnapshotUpdated.from(updated, now)
            );
        }

        int updatedRows = reservationRepository.updateStatusToReleased(reservationId, reason, now, now);
        if (updatedRows == 0) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                    "Reservation state changed concurrently during release"
            );
        }

        outboxService.enqueue(
                AGG_RESERVATION,
                reservationId,
                OutboxEventType.RESERVATION_RELEASED,
                new OutboxPayloads.ReservationReleased(
                        reservationId,
                        res.orderIntentId(),
                        res.orderId(),
                        res.status(),
                        ReservationStatus.RELEASED,
                        reason,
                        now
                )
        );

        ReleaseReservationResponse response = new ReleaseReservationResponse(
                reservationId, ReservationStatus.RELEASED, reason, now
        );
        if (validKey != null) {
            idempotencyService.saveCompleted(
                    validKey, OP_RELEASE, callerScope, requestHash, 200,
                    objectMapper.writeValueAsString(response), now
            );
        }
        return response;
    }

    private Map<UUID, InventoryBalance> loadBalancesMap(List<StockReservationItem> items) {
        List<UUID> skuIds = items.stream().map(StockReservationItem::skuId).distinct().toList();
        List<InventoryBalance> balances = balanceRepository.findAllBySkuIds(skuIds);
        Map<UUID, InventoryBalance> map = new HashMap<>(balances.size());
        for (InventoryBalance b : balances) {
            map.put(b.skuId(), b);
        }
        return map;
    }

    private static InventoryBalance requireBalance(Map<UUID, InventoryBalance> balanceBySku, UUID skuId) {
        InventoryBalance balance = balanceBySku.get(skuId);
        if (balance == null) {
            throw new InventoryException(ErrorCode.INVENTORY_SKU_NOT_FOUND, "SKU not found: " + skuId);
        }
        return balance;
    }

    private static void backoffJitter() {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5L, 25L));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
