package com.taca.inventory.reservation;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.BalanceService;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.RecordMovementCommand;
import com.taca.inventory.movement.StockAdjustmentSource;
import com.taca.inventory.observability.metrics.InventoryMetrics;
import com.taca.inventory.outbox.OutboxEventType;
import com.taca.inventory.outbox.OutboxService;
import com.taca.inventory.reservation.dto.OutboxPayloads;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class ExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(ExpiryJob.class);
    private static final int MAX_BALANCE_RELEASE_ATTEMPTS = 3;
    private static final String AGG_RESERVATION = "RESERVATION";
    private static final String AGG_INVENTORY_ITEM = "INVENTORY_ITEM";

    private final MySqlAdvisoryLock advisoryLock;
    private final ReservationRepository reservationRepository;
    private final BalanceRepository balanceRepository;
    private final BalanceService balanceService;
    private final MovementService movementService;
    private final OutboxService outboxService;
    private final TransactionTemplate transactionTemplate;
    private final InventoryMetrics inventoryMetrics;
    private final ExpiryProperties properties;
    private final Clock clock;

    @Autowired
    public ExpiryJob(
            MySqlAdvisoryLock advisoryLock,
            ReservationRepository reservationRepository,
            BalanceRepository balanceRepository,
            BalanceService balanceService,
            MovementService movementService,
            OutboxService outboxService,
            PlatformTransactionManager transactionManager,
            InventoryMetrics inventoryMetrics,
            ExpiryProperties properties
    ) {
        this(
                advisoryLock,
                reservationRepository,
                balanceRepository,
                balanceService,
                movementService,
                outboxService,
                new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager must not be null")),
                inventoryMetrics,
                properties,
                Clock.systemUTC()
        );
    }

    public ExpiryJob(
            MySqlAdvisoryLock advisoryLock,
            ReservationRepository reservationRepository,
            BalanceRepository balanceRepository,
            BalanceService balanceService,
            MovementService movementService,
            OutboxService outboxService,
            TransactionTemplate transactionTemplate,
            InventoryMetrics inventoryMetrics,
            ExpiryProperties properties,
            Clock clock
    ) {
        this.advisoryLock = Objects.requireNonNull(advisoryLock, "advisoryLock must not be null");
        this.reservationRepository = Objects.requireNonNull(reservationRepository, "reservationRepository must not be null");
        this.balanceRepository = Objects.requireNonNull(balanceRepository, "balanceRepository must not be null");
        this.balanceService = Objects.requireNonNull(balanceService, "balanceService must not be null");
        this.movementService = Objects.requireNonNull(movementService, "movementService must not be null");
        this.outboxService = Objects.requireNonNull(outboxService, "outboxService must not be null");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate must not be null");
        this.inventoryMetrics = Objects.requireNonNull(inventoryMetrics, "inventoryMetrics must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Scheduled(fixedDelayString = "${inventory.expiry.interval-ms:30000}")
    public ExpirySweepResult runScheduledSweep() {
        return expireDueReservations();
    }

    public ExpirySweepResult expireDueReservations() {
        long startNanos = System.nanoTime();
        String metricResult = "error";
        String metricReason = "exception";
        try {
            ExpirySweepResult result = advisoryLock.withAdvisoryLock(
                    properties.lockName(),
                    properties.lockTimeoutSeconds(),
                    this::runLockedSweep,
                    () -> new ExpirySweepResult(false, 0, 0, 0, 0)
            );
            if (!result.lockAcquired()) {
                metricResult = "skipped";
                metricReason = "lock_busy";
            } else if (result.failed() > 0) {
                metricResult = "partial_failure";
                metricReason = "item_error";
            } else {
                metricResult = "success";
                metricReason = result.expired() > 0 ? "expired" : "none_due";
            }
            return result;
        } finally {
            inventoryMetrics.recordOperationDuration(
                    "expiry_sweep",
                    metricResult,
                    metricReason,
                    Duration.ofNanos(System.nanoTime() - startNanos)
            );
        }
    }

    private ExpirySweepResult runLockedSweep() {
        List<UUID> ids = reservationRepository.findExpiredReservationIds(clock.instant(), properties.batchSize());
        int expired = 0;
        int skipped = 0;
        int failed = 0;

        for (UUID id : ids) {
            try {
                ExpiryOutcome outcome = transactionTemplate.execute(status -> expireSingleReservation(id));
                if (outcome == ExpiryOutcome.EXPIRED) {
                    expired++;
                } else {
                    skipped++;
                }
            } catch (RuntimeException ex) {
                failed++;
                log.warn("Failed to expire reservation_id={} error={}", id, ex.getClass().getSimpleName());
            }
        }

        if (!ids.isEmpty()) {
            log.info("Expiry sweep completed scanned={} expired={} skipped={} failed={}",
                    ids.size(), expired, skipped, failed);
        }
        return new ExpirySweepResult(true, ids.size(), expired, skipped, failed);
    }

    ExpiryOutcome expireSingleReservation(UUID reservationId) {
        Optional<StockReservation> opt = reservationRepository.findByIdForUpdate(reservationId);
        Instant now = clock.instant();
        if (opt.isEmpty() || opt.get().status() != ReservationStatus.RESERVED || opt.get().expiresAt().isAfter(now)) {
            return ExpiryOutcome.SKIPPED;
        }

        StockReservation reservation = opt.get();
        List<StockReservationItem> items = reservationRepository.findItemsByReservationId(reservationId);
        List<UUID> skuIds = items.stream().map(StockReservationItem::skuId).distinct().toList();
        Map<UUID, InventoryBalance> balances = balanceRepository.findAllBySkuIds(skuIds).stream()
                .collect(Collectors.toMap(InventoryBalance::skuId, Function.identity()));

        for (StockReservationItem item : items) {
            InventoryBalance initialBalance = balances.get(item.skuId());
            if (initialBalance == null) {
                throw new InventoryException(
                        ErrorCode.INVENTORY_SKU_NOT_FOUND,
                        "SKU not found for expiry: " + item.skuId()
                );
            }

            InventoryBalance updatedBalance = releaseBalanceWithRetry(
                    item.skuId(), initialBalance.version(), item.quantity()
            );

            movementService.recordMovement(new RecordMovementCommand(
                    null,
                    item.skuId(),
                    reservationId,
                    reservation.orderIntentId(),
                    item.quantity(),
                    -item.quantity(),
                    MovementReason.EXPIRE,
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
        }

        int updated = reservationRepository.updateStatusToExpired(reservationId, now, now);
        if (updated == 0) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                    "Reservation state changed concurrently before expiry: " + reservationId
            );
        }

        outboxService.enqueue(
                AGG_RESERVATION,
                reservationId,
                OutboxEventType.RESERVATION_EXPIRED,
                new OutboxPayloads.ReservationExpired(
                        reservationId,
                        reservation.orderIntentId(),
                        ReservationStatus.EXPIRED,
                        now
                )
        );

        return ExpiryOutcome.EXPIRED;
    }

    private InventoryBalance releaseBalanceWithRetry(UUID skuId, long initialVersion, long quantity) {
        long version = initialVersion;
        for (int attempt = 1; attempt <= MAX_BALANCE_RELEASE_ATTEMPTS; attempt++) {
            try {
                return balanceService.releaseBalance(skuId, version, quantity);
            } catch (InventoryException ex) {
                if (ex.getErrorCode() != ErrorCode.INVENTORY_CONCURRENCY_CONFLICT
                        || attempt == MAX_BALANCE_RELEASE_ATTEMPTS) {
                    throw ex;
                }
                InventoryBalance latest = balanceRepository.findBySkuId(skuId)
                        .orElseThrow(() -> new InventoryException(
                                ErrorCode.INVENTORY_SKU_NOT_FOUND,
                                "SKU not found for expiry: " + skuId
                        ));
                version = latest.version();
            }
        }
        throw new IllegalStateException("Unreachable retry termination for SKU " + skuId);
    }

    enum ExpiryOutcome {
        EXPIRED,
        SKIPPED
    }
}