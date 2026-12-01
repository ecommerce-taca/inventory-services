package com.taca.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.BalanceService;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.uuid.UuidBinaryCodec;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.ReconciliationResult;
import com.taca.inventory.movement.RecordMovementCommand;
import com.taca.inventory.movement.StockAdjustmentSource;
import com.taca.inventory.observability.metrics.InventoryMetrics;
import com.taca.inventory.outbox.OutboxService;
import com.taca.inventory.reservation.dto.CommitReservationRequest;
import com.taca.inventory.reservation.dto.ReserveItemRequest;
import com.taca.inventory.reservation.dto.ReserveRequest;
import com.taca.inventory.reservation.dto.ReserveResponse;
import com.taca.inventory.support.AbstractMySqlIntegrationTest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class ExpiryJobIntegrationTest extends AbstractMySqlIntegrationTest {

    private static final UUID SEED_OVERDUE_RESERVATION_ID =
            UUID.fromString("01938000-0000-7000-8000-000000000202");

    @Autowired private DataSource dataSource;
    @Autowired private ReservationService reservationService;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private BalanceRepository balanceRepository;
    @Autowired private BalanceService balanceService;
    @Autowired private MovementService movementService;
    @Autowired private OutboxService outboxService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private InventoryMetrics inventoryMetrics;
    @Autowired private ExpiryProperties expiryProperties;
    @Autowired private ExpiryJob expiryJob;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void shieldSeedOverdueReservation() {
        // Prevent ExpiryJobIntegrationTest from mutating Liquibase 011 seed fixture (SKU_A)
        // regardless of JUnit test class execution order in the shared MySQL container.
        forceExpiresAt(SEED_OVERDUE_RESERVATION_ID, Instant.now().plus(1, ChronoUnit.DAYS));
    }

    @AfterEach
    void restoreSeedOverdueReservation() {
        forceExpiresAt(SEED_OVERDUE_RESERVATION_ID, Instant.now().minus(30, ChronoUnit.MINUTES));
    }

    @Test
    void iInt02_twoInstancesRaceOnExpiredReservations_onlyOneProcessesAndBalancesReconcile() throws Exception {
        UUID sku1 = UuidV7.generate();
        UUID sku2 = UuidV7.generate();
        seedSku(sku1, 20L);
        seedSku(sku2, 15L);

        ReserveResponse res1 = reservationService.reserve(
                "idem-exp-1-" + UuidV7.generate(),
                "INTERNAL",
                new ReserveRequest(
                        UuidV7.generate(),
                        null,
                        List.of(
                                new ReserveItemRequest(sku1, 5L),
                                new ReserveItemRequest(sku2, 3L)
                        )
                )
        );
        ReserveResponse res2 = reservationService.reserve(
                "idem-exp-2-" + UuidV7.generate(),
                "INTERNAL",
                new ReserveRequest(
                        UuidV7.generate(),
                        null,
                        List.of(new ReserveItemRequest(sku1, 4L))
                )
        );

        Instant pastExpiry = Instant.now().minus(10, ChronoUnit.MINUTES);
        forceExpiresAt(res1.reservationId(), pastExpiry);
        forceExpiresAt(res2.reservationId(), pastExpiry);

        ExpiryJob secondInstance = new ExpiryJob(
                new MySqlAdvisoryLock(dataSource),
                reservationRepository,
                balanceRepository,
                balanceService,
                movementService,
                outboxService,
                new TransactionTemplate(transactionManager),
                inventoryMetrics,
                expiryProperties,
                Clock.systemUTC()
        );

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<ExpirySweepResult> task1 = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return expiryJob.expireDueReservations();
            };
            Callable<ExpirySweepResult> task2 = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return secondInstance.expireDueReservations();
            };

            Future<ExpirySweepResult> f1 = pool.submit(task1);
            Future<ExpirySweepResult> f2 = pool.submit(task2);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            ExpirySweepResult r1 = f1.get(15, TimeUnit.SECONDS);
            ExpirySweepResult r2 = f2.get(15, TimeUnit.SECONDS);

            assertThat(r1.failed()).isZero();
            assertThat(r2.failed()).isZero();
            assertThat(r1.expired() + r2.expired()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }

        // Repeat sweep must be a no-op
        ExpirySweepResult repeat = expiryJob.expireDueReservations();
        assertThat(repeat.lockAcquired()).isTrue();
        assertThat(repeat.expired()).isZero();

        InventoryBalance bal1 = balanceRepository.findBySkuId(sku1).orElseThrow();
        InventoryBalance bal2 = balanceRepository.findBySkuId(sku2).orElseThrow();
        assertThat(bal1.qtyAvailable()).isEqualTo(20L);
        assertThat(bal1.qtyReserved()).isZero();
        assertThat(bal2.qtyAvailable()).isEqualTo(15L);
        assertThat(bal2.qtyReserved()).isZero();

        ReconciliationResult rec1 = movementService.reconcileBalance(bal1);
        ReconciliationResult rec2 = movementService.reconcileBalance(bal2);
        assertThat(rec1.matched()).isTrue();
        assertThat(rec2.matched()).isTrue();

        StockReservation loaded1 = reservationRepository.findById(res1.reservationId()).orElseThrow();
        StockReservation loaded2 = reservationRepository.findById(res2.reservationId()).orElseThrow();
        assertThat(loaded1.status()).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(loaded1.expiredAt()).isNotNull();
        assertThat(loaded2.status()).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(loaded2.expiredAt()).isNotNull();

        Integer expiredOutboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE event_type = 'inventory.reservation.expired' AND aggregate_id IN (?, ?)",
                Integer.class,
                UuidBinaryCodec.toBytes(res1.reservationId()),
                UuidBinaryCodec.toBytes(res2.reservationId())
        );
        assertThat(expiredOutboxCount).isEqualTo(2);

        Integer expireMovementCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_movements WHERE reason = 'EXPIRE' AND reservation_id IN (?, ?)",
                Integer.class,
                UuidBinaryCodec.toBytes(res1.reservationId()),
                UuidBinaryCodec.toBytes(res2.reservationId())
        );
        assertThat(expireMovementCount).isEqualTo(3);
    }

    @Test
    void mySqlAdvisoryLock_contentionReturnsBusyAndReleasesAfterCompletion() throws Exception {
        MySqlAdvisoryLock lock1 = new MySqlAdvisoryLock(dataSource);
        MySqlAdvisoryLock lock2 = new MySqlAdvisoryLock(dataSource);
        String lockName = "inventory:test-lock:" + UuidV7.generate();

        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean secondAcquiredWhileHeld = new AtomicBoolean(true);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> holder = pool.submit(() -> lock1.withAdvisoryLock(
                    lockName,
                    2,
                    () -> {
                        acquired.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "held";
                    },
                    () -> "busy"
            ));

            assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue();

            String contender = lock2.withAdvisoryLock(
                    lockName,
                    0,
                    () -> {
                        secondAcquiredWhileHeld.set(true);
                        return "acquired";
                    },
                    () -> {
                        secondAcquiredWhileHeld.set(false);
                        return "busy";
                    }
            );
            assertThat(contender).isEqualTo("busy");
            assertThat(secondAcquiredWhileHeld.get()).isFalse();

            release.countDown();
            assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo("held");

            String afterRelease = lock2.withAdvisoryLock(lockName, 1, () -> "acquired", () -> "busy");
            assertThat(afterRelease).isEqualTo("acquired");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void nonExpiredAndAlreadyCommittedReservations_areUntouchedBySweep() {
        UUID sku = UuidV7.generate();
        seedSku(sku, 10L);

        ReserveResponse activeFuture = reservationService.reserve(
                "idem-future-" + UuidV7.generate(),
                "INTERNAL",
                new ReserveRequest(UuidV7.generate(), null, List.of(new ReserveItemRequest(sku, 3L)))
        );
        ReserveResponse committedPast = reservationService.reserve(
                "idem-committed-" + UuidV7.generate(),
                "INTERNAL",
                new ReserveRequest(UuidV7.generate(), null, List.of(new ReserveItemRequest(sku, 2L)))
        );
        reservationService.commit(
                committedPast.reservationId(),
                "idem-commit-" + UuidV7.generate(),
                "INTERNAL",
                new CommitReservationRequest(UuidV7.generate(), "test-commit")
        );
        forceExpiresAt(committedPast.reservationId(), Instant.now().minus(10, ChronoUnit.MINUTES));

        ExpirySweepResult sweep = expiryJob.expireDueReservations();
        assertThat(sweep.lockAcquired()).isTrue();
        assertThat(sweep.expired()).isZero();

        assertThat(reservationRepository.findById(activeFuture.reservationId()).orElseThrow().status())
                .isEqualTo(ReservationStatus.RESERVED);
        assertThat(reservationRepository.findById(committedPast.reservationId()).orElseThrow().status())
                .isEqualTo(ReservationStatus.COMMITTED);

        InventoryBalance bal = balanceRepository.findBySkuId(sku).orElseThrow();
        assertThat(bal.qtyAvailable()).isEqualTo(5L);
        assertThat(bal.qtyReserved()).isEqualTo(3L);
    }

    private void seedSku(UUID skuId, long initialQty) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        balanceRepository.insertIfAbsent(new InventoryBalance(
                UuidV7.generate(),
                skuId,
                UuidV7.generate(),
                UuidV7.generate(),
                "SKU-" + skuId.toString().substring(0, 8),
                InventoryItemStatus.ACTIVE,
                initialQty,
                0L,
                1L,
                1L,
                now,
                now
        ));
        movementService.recordMovement(new RecordMovementCommand(
                null,
                skuId,
                null,
                null,
                initialQty,
                0L,
                MovementReason.INITIALIZE,
                StockAdjustmentSource.SYSTEM,
                null,
                "seed-" + skuId,
                now
        ));
    }

    private void forceExpiresAt(UUID reservationId, Instant expiresAt) {
        jdbcTemplate.update(
                "UPDATE stock_reservations SET expires_at = ? WHERE id = ?",
                Timestamp.from(expiresAt.atOffset(ZoneOffset.UTC).toInstant()),
                UuidBinaryCodec.toBytes(reservationId)
        );
    }
}
