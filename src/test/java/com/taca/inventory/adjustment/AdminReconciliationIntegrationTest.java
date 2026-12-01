package com.taca.inventory.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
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
import com.taca.inventory.reservation.ReservationService;
import com.taca.inventory.reservation.dto.ReserveItemRequest;
import com.taca.inventory.reservation.dto.ReserveRequest;
import com.taca.inventory.support.AbstractMySqlIntegrationTest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

class AdminReconciliationIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private BalanceRepository balanceRepository;
    @Autowired private MovementService movementService;
    @Autowired private ReservationService reservationService;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void iApi14_adminReconciliation_requiresStepUpAndReportsMatchedAndMismatchReadOnly() throws Exception {
        UUID shopId = UuidV7.generate();
        UUID matchedSku = UuidV7.generate();
        UUID mismatchSku = UuidV7.generate();
        UUID adminId = UuidV7.generate();

        seedSku(matchedSku, shopId, 20L);
        seedSku(mismatchSku, shopId, 10L);

        // Create 1 active reservation on matchedSku (available=17, reserved=3)
        reservationService.reserve(
                "idem-rec-" + UuidV7.generate(),
                "INTERNAL",
                new ReserveRequest(UuidV7.generate(), null, List.of(new ReserveItemRequest(matchedSku, 3L)))
        );

        // Simulate drift on mismatchSku: balance qty_available becomes 15 while movement sum stays 10 (difference = +5)
        jdbcTemplate.update(
                "UPDATE inventory_items SET qty_available = 15 WHERE sku_id = ?",
                UuidBinaryCodec.toBytes(mismatchSku)
        );

        // Auth checks: 401 unauthenticated
        mockMvc.perform(get("/admin/inventory/reconciliation"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_UNAUTHENTICATED"));

        // 403 without MFA step-up
        mockMvc.perform(get("/admin/inventory/reconciliation")
                        .header("X-User-ID", adminId.toString())
                        .header("X-User-Roles", "ADMIN")
                        .header("X-User-Permissions", AdminInventoryController.PERMISSION_RECONCILIATION_READ)
                        .header("X-MFA-Step-Up", "false"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_FORBIDDEN"));

        // 403 without required permission
        mockMvc.perform(get("/admin/inventory/reconciliation")
                        .header("X-User-ID", adminId.toString())
                        .header("X-User-Roles", "ADMIN")
                        .header("X-MFA-Step-Up", "true"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_FORBIDDEN"));

        // Query matchedSku -> MATCHED, difference=0, active_reservations=1
        mockMvc.perform(get("/admin/inventory/reconciliation")
                        .param("sku_id", matchedSku.toString())
                        .header("X-User-ID", adminId.toString())
                        .header("X-User-Roles", "ADMIN")
                        .header("X-User-Permissions", AdminInventoryController.PERMISSION_RECONCILIATION_READ)
                        .header("X-MFA-Step-Up", "true")
                        .header("X-Request-ID", "req-rec-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].sku_id").value(matchedSku.toString()))
                .andExpect(jsonPath("$.data[0].balance.available_qty").value(17))
                .andExpect(jsonPath("$.data[0].balance.reserved_qty").value(3))
                .andExpect(jsonPath("$.data[0].movement_sum.delta_available").value(17))
                .andExpect(jsonPath("$.data[0].movement_sum.delta_reserved").value(3))
                .andExpect(jsonPath("$.data[0].active_reservations").value(1))
                .andExpect(jsonPath("$.data[0].difference").value(0))
                .andExpect(jsonPath("$.data[0].reconciliation_status").value("MATCHED"))
                .andExpect(jsonPath("$.meta.request_id").value("req-rec-1"));

        // Query shop with status=MISMATCH -> returns only mismatchSku with difference=5
        mockMvc.perform(get("/admin/inventory/reconciliation")
                        .param("shop_id", shopId.toString())
                        .param("status", "MISMATCH")
                        .header("X-User-ID", adminId.toString())
                        .header("X-User-Roles", "SUPER_ADMIN")
                        .header("X-User-Permissions", AdminInventoryController.PERMISSION_RECONCILIATION_READ)
                        .header("X-MFA-Step-Up", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].sku_id").value(mismatchSku.toString()))
                .andExpect(jsonPath("$.data[0].difference").value(5))
                .andExpect(jsonPath("$.data[0].reconciliation_status").value("MISMATCH"));

        // Strictly read-only: mismatchSku balance was NOT modified by GET
        InventoryBalance after = balanceRepository.findBySkuId(mismatchSku).orElseThrow();
        assertThat(after.qtyAvailable()).isEqualTo(15L);
    }

    private void seedSku(UUID skuId, UUID shopId, long initialQty) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        balanceRepository.insertIfAbsent(new InventoryBalance(
                UuidV7.generate(),
                skuId,
                UuidV7.generate(),
                shopId,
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
}