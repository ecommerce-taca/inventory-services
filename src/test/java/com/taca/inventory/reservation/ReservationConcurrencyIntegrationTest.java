package com.taca.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.uuid.UuidBinaryCodec;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.RecordMovementCommand;
import com.taca.inventory.movement.StockAdjustmentSource;
import com.taca.inventory.support.AbstractMySqlIntegrationTest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class ReservationConcurrencyIntegrationTest extends AbstractMySqlIntegrationTest {

    private static final String RESERVATIONS_URL = "/internal/inventory/reservations";
    private static final String HEADER_TOKEN = "X-Internal-Service-Token";
    private static final String HEADER_REQUEST_ID = "X-Request-ID";
    private static final String HEADER_IDEMPOTENCY_KEY = "Idempotency-Key";

    @Autowired private MockMvc mockMvc;
    @Autowired private BalanceRepository balanceRepository;
    @Autowired private MovementService movementService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void iApi05_concurrentReserveSameSku_neverOversellsAndReconciles() throws Exception {
        UUID sku = UuidV7.generate();
        Instant now = Instant.now();
        balanceRepository.insertIfAbsent(new InventoryBalance(
                UuidV7.generate(), sku, UuidV7.generate(), UuidV7.generate(),
                "CONC-SKU-5", InventoryItemStatus.ACTIVE, 5L, 0L, 0L, 1L, now, now
        ));
        movementService.recordMovement(new RecordMovementCommand(
                null, sku, null, null, 5L, 0L,
                MovementReason.INITIALIZE, StockAdjustmentSource.SYSTEM, null, "seed-" + sku, now
        ));

        int threads = 16;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger createdCount = new AtomicInteger();
        AtomicInteger conflictCount = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit((Callable<Void>) () -> {
                    String payload = objectMapper.writeValueAsString(Map.of(
                            "order_intent_id", UuidV7.generate(),
                            "items", List.of(Map.of("sku_id", sku, "quantity", 1))
                    ));
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);

                    MvcResult res = mockMvc.perform(post(RESERVATIONS_URL)
                                    .header(HEADER_TOKEN, INTERNAL_TOKEN)
                                    .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                                    .header(HEADER_IDEMPOTENCY_KEY, "idem-" + UuidV7.generate())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(payload))
                            .andReturn();
                    int status = res.getResponse().getStatus();
                    if (status == 201) {
                        createdCount.incrementAndGet();
                    } else if (status == 409) {
                        conflictCount.incrementAndGet();
                    } else {
                        throw new AssertionError("Unexpected status " + status + ": " + res.getResponse().getContentAsString());
                    }
                    return null;
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(createdCount.get()).isEqualTo(5);
        assertThat(conflictCount.get()).isEqualTo(11);

        InventoryBalance finalBal = balanceRepository.findBySkuId(sku).orElseThrow();
        assertThat(finalBal.qtyAvailable()).isZero();
        assertThat(finalBal.qtyReserved()).isEqualTo(5L);
        assertThat(movementService.reconcileBalance(finalBal).matched()).isTrue();
    }

    @Test
    void concurrentDuplicateIdempotencyKeyRace_reservesOnlyOnce() throws Exception {
        UUID sku = UuidV7.generate();
        Instant now = Instant.now();
        balanceRepository.insertIfAbsent(new InventoryBalance(
                UuidV7.generate(), sku, UuidV7.generate(), UuidV7.generate(),
                "RACE-IDEM-SKU", InventoryItemStatus.ACTIVE, 10L, 0L, 0L, 1L, now, now
        ));
        movementService.recordMovement(new RecordMovementCommand(
                null, sku, null, null, 10L, 0L,
                MovementReason.INITIALIZE, StockAdjustmentSource.SYSTEM, null, "seed-" + sku, now
        ));

        String sharedIdemKey = "idem-race-" + UuidV7.generate();
        String payload = objectMapper.writeValueAsString(Map.of(
                "order_intent_id", UuidV7.generate(),
                "items", List.of(Map.of("sku_id", sku, "quantity", 3))
        ));

        int threads = 6;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        Set<String> returnedReservationIds = ConcurrentHashMap.newKeySet();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit((Callable<Void>) () -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);

                    MvcResult res = mockMvc.perform(post(RESERVATIONS_URL)
                                    .header(HEADER_TOKEN, INTERNAL_TOKEN)
                                    .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                                    .header(HEADER_IDEMPOTENCY_KEY, sharedIdemKey)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(payload))
                            .andReturn();
                    int status = res.getResponse().getStatus();
                    if (status == 201 || status == 200) {
                        JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
                        returnedReservationIds.add(root.path("data").path("reservation_id").asText());
                    } else if (status != 409) {
                        throw new AssertionError("Unexpected status " + status + ": " + res.getResponse().getContentAsString());
                    }
                    return null;
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(returnedReservationIds).hasSize(1);
        InventoryBalance finalBal = balanceRepository.findBySkuId(sku).orElseThrow();
        assertThat(finalBal.qtyAvailable()).isEqualTo(7L);
        assertThat(finalBal.qtyReserved()).isEqualTo(3L);
        Integer reserveMovements = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_movements WHERE sku_id = ? AND reason = 'RESERVE'",
                Integer.class, UuidBinaryCodec.toBytes(sku)
        );
        assertThat(reserveMovements).isEqualTo(1);
        assertThat(movementService.reconcileBalance(finalBal).matched()).isTrue();
    }
}
