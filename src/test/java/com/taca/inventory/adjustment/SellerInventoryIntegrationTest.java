package com.taca.inventory.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

class SellerInventoryIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private BalanceRepository balanceRepository;
    @Autowired private MovementService movementService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void iApi11_sellerInventoryList_enforcesShopScopeAndPaginationAndLowStock() throws Exception {
        UUID shopA = UuidV7.generate();
        UUID shopB = UuidV7.generate();
        UUID skuLow = UuidV7.generate();
        UUID skuHigh = UuidV7.generate();
        UUID skuOtherShop = UuidV7.generate();
        UUID sellerUserId = UuidV7.generate();

        seedSku(skuLow, shopA, 3L, InventoryItemStatus.ACTIVE);
        seedSku(skuHigh, shopA, 25L, InventoryItemStatus.ACTIVE);
        seedSku(skuOtherShop, shopB, 100L, InventoryItemStatus.ACTIVE);

        // Unauthenticated -> 401
        mockMvc.perform(get("/seller/inventory"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_UNAUTHENTICATED"));

        // Non-seller role -> 403
        mockMvc.perform(get("/seller/inventory")
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "CUSTOMER"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_FORBIDDEN"));

        // Own shop returns only shopA items (never shopB even if client passes spoofed shop_id)
        mockMvc.perform(get("/seller/inventory")
                        .param("shop_id", shopB.toString())
                        .param("page", "1")
                        .param("size", "10")
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString())
                        .header("X-Request-ID", "req-list-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.meta.request_id").value("req-list-1"))
                .andExpect(jsonPath("$.meta.page").value(1))
                .andExpect(jsonPath("$.meta.size").value(10))
                .andExpect(jsonPath("$.meta.total").value(2))
                .andExpect(jsonPath("$.meta.total_pages").value(1));

        // Filtering by low-stock SKU verifies low_stock=true
        mockMvc.perform(get("/seller/inventory")
                        .param("sku_id", skuLow.toString())
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER_STAFF")
                        .header("X-User-Shop-Scope", shopA.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].sku_id").value(skuLow.toString()))
                .andExpect(jsonPath("$.data[0].available_qty").value(3))
                .andExpect(jsonPath("$.data[0].low_stock").value(true));

        // Filtering by other shop's SKU returns 0 items (no cross-shop leak)
        mockMvc.perform(get("/seller/inventory")
                        .param("sku_id", skuOtherShop.toString())
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0))
                .andExpect(jsonPath("$.meta.total").value(0));
    }

    @Test
    void iApi12_sellerAdjustValid_updatesBalanceMovementAuditOutboxAndReplaysIdempotently() throws Exception {
        UUID shopA = UuidV7.generate();
        UUID sku = UuidV7.generate();
        UUID sellerUserId = UuidV7.generate();
        seedSku(sku, shopA, 10L, InventoryItemStatus.ACTIVE);

        String idemKey = "idem-adj-" + UuidV7.generate();
        String body = objectMapper.writeValueAsString(Map.of(
                "delta_available", 15,
                "reason", "Restock shipment #42",
                "version", 1
        ));

        mockMvc.perform(patch("/seller/inventory/{skuId}/adjust", sku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString())
                        .header("Idempotency-Key", idemKey)
                        .header("X-Request-ID", "req-adj-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sku_id").value(sku.toString()))
                .andExpect(jsonPath("$.data.available_qty").value(25))
                .andExpect(jsonPath("$.data.reserved_qty").value(0))
                .andExpect(jsonPath("$.data.version").value(2))
                .andExpect(jsonPath("$.meta.request_id").value("req-adj-1"));

        // Idempotent replay with same key & body returns exact 200 without duplicating ledger/audit/outbox
        mockMvc.perform(patch("/seller/inventory/{skuId}/adjust", sku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString())
                        .header("Idempotency-Key", idemKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available_qty").value(25))
                .andExpect(jsonPath("$.data.version").value(2));

        // Same key with different payload -> 409 INVENTORY_IDEMPOTENCY_CONFLICT
        String differentBody = objectMapper.writeValueAsString(Map.of(
                "delta_available", 5,
                "reason", "Different delta",
                "version", 1
        ));
        mockMvc.perform(patch("/seller/inventory/{skuId}/adjust", sku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(differentBody)
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString())
                        .header("Idempotency-Key", idemKey))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_IDEMPOTENCY_CONFLICT"));

        byte[] skuBytes = UuidBinaryCodec.toBytes(sku);
        Integer adjMovements = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_movements WHERE sku_id = ? AND reason = 'ADJUSTMENT' AND source = 'SELLER'",
                Integer.class,
                skuBytes
        );
        assertThat(adjMovements).isEqualTo(1);

        Integer auditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inventory_audits WHERE sku_id = ? AND operation = 'ADJUST' AND reason = 'Restock shipment #42'",
                Integer.class,
                skuBytes
        );
        assertThat(auditCount).isEqualTo(1);

        Integer outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type IN ('inventory.stock_snapshot.updated', 'inventory.adjusted')",
                Integer.class,
                skuBytes
        );
        assertThat(outboxCount).isEqualTo(2);

        InventoryBalance bal = balanceRepository.findBySkuId(sku).orElseThrow();
        assertThat(movementService.reconcileBalance(bal).matched()).isTrue();
    }

    @Test
    void iApi13_invalidAdjustmentsAndCrossShopIdor_leaveBalanceUnchanged() throws Exception {
        UUID shopA = UuidV7.generate();
        UUID shopB = UuidV7.generate();
        UUID activeSku = UuidV7.generate();
        UUID disabledSku = UuidV7.generate();
        UUID sellerUserId = UuidV7.generate();

        seedSku(activeSku, shopA, 5L, InventoryItemStatus.ACTIVE);
        seedSku(disabledSku, shopA, 5L, InventoryItemStatus.DISABLED);

        // Cross-shop IDOR -> 403
        mockMvc.perform(patch("/seller/inventory/{skuId}/adjust", activeSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("delta_available", 2, "reason", "Hack", "version", 1)))
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopB.toString())
                        .header("Idempotency-Key", "idem-idor-" + UuidV7.generate()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_FORBIDDEN"));

        // Negative resulting balance -> 409 INVENTORY_STOCK_INSUFFICIENT
        mockMvc.perform(patch("/seller/inventory/{skuId}/adjust", activeSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("delta_available", -6, "reason", "Damage", "version", 1)))
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString())
                        .header("Idempotency-Key", "idem-neg-" + UuidV7.generate()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_STOCK_INSUFFICIENT"));

        // Wrong version -> 409 INVENTORY_CONCURRENCY_CONFLICT
        mockMvc.perform(patch("/seller/inventory/{skuId}/adjust", activeSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("delta_available", 2, "reason", "Count", "version", 99)))
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString())
                        .header("Idempotency-Key", "idem-ver-" + UuidV7.generate()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_CONCURRENCY_CONFLICT"));

        // Blank reason -> 400 INVENTORY_ADJUSTMENT_INVALID
        mockMvc.perform(patch("/seller/inventory/{skuId}/adjust", activeSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("delta_available", 2, "reason", "   ", "version", 1)))
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString())
                        .header("Idempotency-Key", "idem-reason-" + UuidV7.generate()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_ADJUSTMENT_INVALID"));

        // Disabled SKU -> 409 INVENTORY_SKU_DISABLED
        mockMvc.perform(patch("/seller/inventory/{skuId}/adjust", disabledSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("delta_available", 2, "reason", "Restock", "version", 1)))
                        .header("X-User-ID", sellerUserId.toString())
                        .header("X-User-Roles", "SELLER")
                        .header("X-User-Shop-Scope", shopA.toString())
                        .header("Idempotency-Key", "idem-dis-" + UuidV7.generate()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_SKU_DISABLED"));

        // Balance unchanged
        InventoryBalance bal = balanceRepository.findBySkuId(activeSku).orElseThrow();
        assertThat(bal.qtyAvailable()).isEqualTo(5L);
        assertThat(bal.version()).isEqualTo(1L);
    }

    private void seedSku(UUID skuId, UUID shopId, long initialQty, InventoryItemStatus status) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        balanceRepository.insertIfAbsent(new InventoryBalance(
                UuidV7.generate(),
                skuId,
                UuidV7.generate(),
                shopId,
                "SKU-" + skuId.toString().substring(0, 8),
                status,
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
}