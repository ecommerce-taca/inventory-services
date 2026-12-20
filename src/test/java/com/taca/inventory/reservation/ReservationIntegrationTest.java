package com.taca.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class ReservationIntegrationTest extends AbstractMySqlIntegrationTest {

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
    void iApi03_reserveMultiSku_succeedsAndWritesMovementsAndOutboxAtomically() throws Exception {
        UUID sku1 = UuidV7.generate();
        UUID sku2 = UuidV7.generate();
        seedSku(sku1, 10L, InventoryItemStatus.ACTIVE);
        seedSku(sku2, 8L, InventoryItemStatus.ACTIVE);

        String requestId = "req-" + UuidV7.generate();
        String idemKey = "idem-" + UuidV7.generate();
        UUID orderIntentId = UuidV7.generate();

        String payload = objectMapper.writeValueAsString(Map.of(
                "order_intent_id", orderIntentId,
                "items", List.of(
                        Map.of("sku_id", sku1, "quantity", 3),
                        Map.of("sku_id", sku2, "quantity", 2)
                )
        ));

        MvcResult result = mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, requestId)
                        .header(HEADER_IDEMPOTENCY_KEY, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.reservation_id").isNotEmpty())
                .andExpect(jsonPath("$.data.status").value("RESERVED"))
                .andExpect(jsonPath("$.data.expires_at").isNotEmpty())
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.meta.request_id").value(requestId))
                .andReturn();

        UUID resId = UUID.fromString(
                objectMapper.readTree(result.getResponse().getContentAsString())
                        .path("data").path("reservation_id").asText()
        );

        mockMvc.perform(get(RESERVATIONS_URL + "/" + resId)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reservation_id").value(resId.toString()))
                .andExpect(jsonPath("$.data.status").value("RESERVED"));
        mockMvc.perform(get(RESERVATIONS_URL + "/" + resId))
                .andExpect(status().isUnauthorized());

        assertBalance(sku1, 7L, 3L);
        assertBalance(sku2, 6L, 2L);
        assertThat(countMovements(sku1, "RESERVE")).isEqualTo(1);
        assertThat(countMovements(sku2, "RESERVE")).isEqualTo(1);

        List<Map<String, Object>> outboxRows = jdbcTemplate.queryForList(
                "SELECT event_type, traceparent, request_id FROM outbox_events WHERE request_id = ?",
                requestId
        );
        assertThat(outboxRows)
                .extracting(r -> (String) r.get("event_type"))
                .contains("inventory.reservation.created", "inventory.stock_snapshot.updated");
        assertThat(outboxRows).allSatisfy(r -> assertThat((String) r.get("traceparent")).isNotBlank());

        assertThat(reconcile(sku1)).isTrue();
        assertThat(reconcile(sku2)).isTrue();
        assertThat(resId).isNotNull();
    }

    @Test
    void iApi04_and_iInt04_insufficientOrDisabledSku_rollsBackEntireTransaction() throws Exception {
        UUID sku1 = UuidV7.generate();
        UUID sku2 = UuidV7.generate();
        UUID disabledSku = UuidV7.generate();
        seedSku(sku1, 10L, InventoryItemStatus.ACTIVE);
        seedSku(sku2, 2L, InventoryItemStatus.ACTIVE);
        seedSku(disabledSku, 10L, InventoryItemStatus.DISABLED);

        long ver1 = balanceRepository.findBySkuId(sku1).orElseThrow().version();
        int outboxBefore = countTotalOutbox();

        // Insufficient second SKU
        UUID intent1 = UuidV7.generate();
        mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .header(HEADER_IDEMPOTENCY_KEY, "idem-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "order_intent_id", intent1,
                                "items", List.of(
                                        Map.of("sku_id", sku1, "quantity", 4),
                                        Map.of("sku_id", sku2, "quantity", 5)
                                )
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_STOCK_INSUFFICIENT"));

        assertBalance(sku1, 10L, 0L);
        assertBalance(sku2, 2L, 0L);
        assertThat(balanceRepository.findBySkuId(sku1).orElseThrow().version()).isEqualTo(ver1);
        assertThat(countReservationsByIntent(intent1)).isZero();
        assertThat(countMovements(sku1, "RESERVE")).isZero();
        assertThat(countTotalOutbox()).isEqualTo(outboxBefore);

        // Disabled SKU
        UUID intent2 = UuidV7.generate();
        mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .header(HEADER_IDEMPOTENCY_KEY, "idem-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "order_intent_id", intent2,
                                "items", List.of(
                                        Map.of("sku_id", sku1, "quantity", 2),
                                        Map.of("sku_id", disabledSku, "quantity", 1)
                                )
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_SKU_DISABLED"));

        assertBalance(sku1, 10L, 0L);
        assertThat(countReservationsByIntent(intent2)).isZero();
        assertThat(countTotalOutbox()).isEqualTo(outboxBefore);
    }

    @Test
    void iApi06_and_iApi07_idempotencyReplayAndPayloadConflict() throws Exception {
        UUID sku = UuidV7.generate();
        seedSku(sku, 10L, InventoryItemStatus.ACTIVE);

        String idemKey = "idem-" + UuidV7.generate();
        UUID intentId = UuidV7.generate();
        String payload = objectMapper.writeValueAsString(Map.of(
                "order_intent_id", intentId,
                "items", List.of(Map.of("sku_id", sku, "quantity", 3))
        ));

        MvcResult first = mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .header(HEADER_IDEMPOTENCY_KEY, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();

        String resId = objectMapper.readTree(first.getResponse().getContentAsString())
                .path("data").path("reservation_id").asText();
        int outboxAfterFirst = countTotalOutbox();

        // I-API-06: Same key, same payload -> replay
        mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .header(HEADER_IDEMPOTENCY_KEY, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.reservation_id").value(resId))
                .andExpect(jsonPath("$.data.items[0].available_after").value(7));

        assertBalance(sku, 7L, 3L);
        assertThat(countMovements(sku, "RESERVE")).isEqualTo(1);
        assertThat(countTotalOutbox()).isEqualTo(outboxAfterFirst);

        // I-API-07: Same key, different payload -> 409 INVENTORY_IDEMPOTENCY_CONFLICT
        String diffPayload = objectMapper.writeValueAsString(Map.of(
                "order_intent_id", intentId,
                "items", List.of(Map.of("sku_id", sku, "quantity", 5))
        ));
        mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .header(HEADER_IDEMPOTENCY_KEY, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(diffPayload))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void iApi08_commitReserved_andDuplicateCommitIsIdempotent() throws Exception {
        UUID sku = UuidV7.generate();
        seedSku(sku, 10L, InventoryItemStatus.ACTIVE);
        UUID resId = createReservation(sku, 4L);
        UUID orderId = UuidV7.generate();
        String body = objectMapper.writeValueAsString(Map.of("order_id", orderId));

        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/commit", resId)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMMITTED"))
                .andExpect(jsonPath("$.data.order_id").value(orderId.toString()));

        assertBalance(sku, 6L, 0L);
        assertThat(countMovements(sku, "COMMIT")).isEqualTo(1);
        assertThat(reconcile(sku)).isTrue();

        // Duplicate commit
        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/commit", resId)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMMITTED"));

        assertBalance(sku, 6L, 0L);
        assertThat(countMovements(sku, "COMMIT")).isEqualTo(1);
    }

    @Test
    void iApi09_releaseReservedAndReleaseCommitted() throws Exception {
        // 1. Release RESERVED
        UUID sku1 = UuidV7.generate();
        seedSku(sku1, 10L, InventoryItemStatus.ACTIVE);
        UUID res1 = createReservation(sku1, 4L);
        String relBody = objectMapper.writeValueAsString(Map.of("reason", "ORDER_CANCELLED"));

        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/release", res1)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(relBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RELEASED"))
                .andExpect(jsonPath("$.data.reason").value("ORDER_CANCELLED"));

        assertBalance(sku1, 10L, 0L);
        assertThat(countMovements(sku1, "RELEASE")).isEqualTo(1);
        assertThat(reconcile(sku1)).isTrue();

        // Duplicate release
        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/release", res1)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(relBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RELEASED"));
        assertThat(countMovements(sku1, "RELEASE")).isEqualTo(1);

        // 2. Release COMMITTED (RELEASE_FROM_COMMITTED)
        UUID sku2 = UuidV7.generate();
        seedSku(sku2, 10L, InventoryItemStatus.ACTIVE);
        UUID res2 = createReservation(sku2, 4L);
        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/commit", res2)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("order_id", UuidV7.generate()))))
                .andExpect(status().isOk());
        assertBalance(sku2, 6L, 0L);

        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/release", res2)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "VNPAY_CANCEL"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RELEASED"));

        assertBalance(sku2, 10L, 0L);
        assertThat(countMovements(sku2, "RELEASE_COMMITTED")).isEqualTo(1);
        assertThat(reconcile(sku2)).isTrue();
    }

    @Test
    void iApi10_invalidStatesExpiredReservationsAndAuthInputErrors() throws Exception {
        UUID sku = UuidV7.generate();
        seedSku(sku, 10L, InventoryItemStatus.ACTIVE);

        // Commit on RELEASED -> 409 INVENTORY_RESERVATION_STATE_INVALID
        UUID releasedId = createReservation(sku, 2L);
        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/release", releasedId)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "CANCELLED"))))
                .andExpect(status().isOk());

        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/commit", releasedId)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("order_id", UuidV7.generate()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_RESERVATION_STATE_INVALID"));

        // Expired reservation -> 409 INVENTORY_RESERVATION_EXPIRED
        UUID expiredId = createReservation(sku, 2L);
        jdbcTemplate.update(
                "UPDATE stock_reservations SET expires_at = ? WHERE id = ?",
                LocalDateTime.ofInstant(Instant.now().minus(5, ChronoUnit.MINUTES), ZoneOffset.UTC),
                UuidBinaryCodec.toBytes(expiredId)
        );

        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/commit", expiredId)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("order_id", UuidV7.generate()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_RESERVATION_EXPIRED"));

        mockMvc.perform(post(RESERVATIONS_URL + "/{id}/release", expiredId)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "TTL_EXPIRED"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_RESERVATION_EXPIRED"));

        // Missing auth -> 401; missing Idempotency-Key -> 400
        String validPayload = objectMapper.writeValueAsString(Map.of(
                "order_intent_id", UuidV7.generate(),
                "items", List.of(Map.of("sku_id", sku, "quantity", 1))
        ));
        mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_IDEMPOTENCY_KEY, "idem-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_UNAUTHENTICATED"));

        mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_INVALID_INPUT"));
    }

    private void seedSku(UUID skuId, long qtyAvailable, InventoryItemStatus status) {
        Instant now = Instant.now();
        balanceRepository.insertIfAbsent(new InventoryBalance(
                UuidV7.generate(), skuId, UuidV7.generate(), UuidV7.generate(),
                "SKU-" + skuId.toString().substring(0, 8), status, qtyAvailable, 0L, 0L, 1L, now, now
        ));
        movementService.recordMovement(new RecordMovementCommand(
                null, skuId, null, null, qtyAvailable, 0L,
                MovementReason.INITIALIZE, StockAdjustmentSource.SYSTEM, null, "seed-" + skuId, now
        ));
    }

    private UUID createReservation(UUID skuId, long quantity) throws Exception {
        String payload = objectMapper.writeValueAsString(Map.of(
                "order_intent_id", UuidV7.generate(),
                "items", List.of(Map.of("sku_id", skuId, "quantity", quantity))
        ));
        MvcResult res = mockMvc.perform(post(RESERVATIONS_URL)
                        .header(HEADER_TOKEN, INTERNAL_TOKEN)
                        .header(HEADER_REQUEST_ID, "req-" + UuidV7.generate())
                        .header(HEADER_IDEMPOTENCY_KEY, "idem-" + UuidV7.generate())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(
                objectMapper.readTree(res.getResponse().getContentAsString())
                        .path("data").path("reservation_id").asText()
        );
    }

    private void assertBalance(UUID skuId, long expectedAvail, long expectedRes) {
        InventoryBalance bal = balanceRepository.findBySkuId(skuId).orElseThrow();
        assertThat(bal.qtyAvailable()).isEqualTo(expectedAvail);
        assertThat(bal.qtyReserved()).isEqualTo(expectedRes);
    }

    private boolean reconcile(UUID skuId) {
        return movementService.reconcileBalance(balanceRepository.findBySkuId(skuId).orElseThrow()).matched();
    }

    private int countMovements(UUID skuId, String reason) {
        Integer c = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_movements WHERE sku_id = ? AND reason = ?",
                Integer.class, UuidBinaryCodec.toBytes(skuId), reason
        );
        return c != null ? c : 0;
    }

    private int countReservationsByIntent(UUID intentId) {
        Integer c = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_reservations WHERE order_intent_id = ?",
                Integer.class, UuidBinaryCodec.toBytes(intentId)
        );
        return c != null ? c : 0;
    }

    private int countTotalOutbox() {
        Integer c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_events", Integer.class);
        return c != null ? c : 0;
    }
}
