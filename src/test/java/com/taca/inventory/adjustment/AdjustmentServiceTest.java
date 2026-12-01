package com.taca.inventory.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.taca.inventory.adjustment.dto.AdjustInventoryRequest;
import com.taca.inventory.adjustment.dto.AdjustInventoryResponse;
import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.BalanceService;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.idempotency.IdempotencyService;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.StockAdjustmentSource;
import com.taca.inventory.movement.StockMovement;
import com.taca.inventory.outbox.OutboxEventType;
import com.taca.inventory.outbox.OutboxService;
import com.taca.inventory.security.ActorContext;
import com.taca.inventory.security.AuthorizationPolicy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

class AdjustmentServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T15:00:00Z");

    private BalanceRepository balanceRepository;
    private BalanceService balanceService;
    private MovementService movementService;
    private InventoryAuditRepository auditRepository;
    private OutboxService outboxService;
    private IdempotencyService idempotencyService;
    private AuthorizationPolicy authorizationPolicy;
    private TransactionTemplate transactionTemplate;
    private AdjustmentService adjustmentService;
    private UUID shopId;
    private UUID userId;

    @BeforeEach
    void setUp() {
        balanceRepository = mock(BalanceRepository.class);
        balanceService = mock(BalanceService.class);
        movementService = mock(MovementService.class);
        auditRepository = mock(InventoryAuditRepository.class);
        outboxService = mock(OutboxService.class);
        idempotencyService = mock(IdempotencyService.class);
        authorizationPolicy = new AuthorizationPolicy();
        transactionTemplate = mock(TransactionTemplate.class);
        ObjectMapper objectMapper = new ObjectMapper();
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            TransactionCallback<Object> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        when(idempotencyService.computeRequestHash(any())).thenReturn("hash-123");
        when(idempotencyService.checkOrEvictExpired(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.empty());

        adjustmentService = new AdjustmentService(
                balanceRepository,
                balanceService,
                movementService,
                auditRepository,
                outboxService,
                idempotencyService,
                authorizationPolicy,
                transactionTemplate,
                objectMapper,
                clock
        );

        shopId = UuidV7.generate();
        userId = UuidV7.generate();
        ActorContext.set(new ActorContext(userId.toString(), Set.of("SELLER"), Set.of(), shopId.toString(), false, false));
    }

    @AfterEach
    void tearDown() {
        ActorContext.clear();
    }

    @Test
    void adjustSellerInventory_rejectsInvalidInputs() {
        UUID skuId = UuidV7.generate();
        assertThatThrownBy(() -> adjustmentService.adjustSellerInventory(skuId, null, new AdjustInventoryRequest(5L, "Restock", 1L)))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_ADJUSTMENT_INVALID);

        assertThatThrownBy(() -> adjustmentService.adjustSellerInventory(skuId, "k1", new AdjustInventoryRequest(0L, "Restock", 1L)))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_ADJUSTMENT_INVALID);

        assertThatThrownBy(() -> adjustmentService.adjustSellerInventory(skuId, "k1", new AdjustInventoryRequest(5L, "   ", 1L)))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_ADJUSTMENT_INVALID);

        assertThatThrownBy(() -> adjustmentService.adjustSellerInventory(skuId, "k1", new AdjustInventoryRequest(5L, "ok", 0L)))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_ADJUSTMENT_INVALID);

        verifyNoInteractions(balanceRepository, balanceService, movementService, auditRepository, outboxService);
    }

    @Test
    void adjustSellerInventory_blocksCrossShopIdorBeforeStatusOrVersionChecks() {
        UUID skuId = UuidV7.generate();
        UUID otherShopId = UuidV7.generate();
        when(balanceRepository.findBySkuId(skuId)).thenReturn(Optional.of(
                balance(skuId, otherShopId, InventoryItemStatus.DISABLED, 10L, 0L, 99L)
        ));

        assertThatThrownBy(() -> adjustmentService.adjustSellerInventory(skuId, "k-idor", new AdjustInventoryRequest(5L, "Restock", 1L)))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_FORBIDDEN);

        verifyNoInteractions(balanceService, movementService, auditRepository, outboxService);
    }

    @Test
    void adjustSellerInventory_happyPathWritesMovementAuditAndDualOutbox() {
        UUID skuId = UuidV7.generate();
        InventoryBalance before = balance(skuId, shopId, InventoryItemStatus.ACTIVE, 10L, 2L, 4L);
        InventoryBalance after = balance(skuId, shopId, InventoryItemStatus.ACTIVE, 15L, 2L, 5L);
        when(balanceRepository.findBySkuId(skuId)).thenReturn(Optional.of(before));
        when(balanceService.adjustAvailable(skuId, 4L, 5L)).thenReturn(after);
        UUID movementId = UuidV7.generate();
        when(movementService.recordMovement(any())).thenReturn(new StockMovement(
                movementId, skuId, null, null, 5L, 0L,
                MovementReason.ADJUSTMENT, StockAdjustmentSource.SELLER, userId, "k-ok", FIXED_NOW
        ));

        AdjustInventoryResponse response = adjustmentService.adjustSellerInventory(
                skuId,
                "k-ok",
                new AdjustInventoryRequest(5L, "Restock", 4L)
        );

        assertThat(response).isEqualTo(new AdjustInventoryResponse(skuId, 15L, 2L, 5L));

        ArgumentCaptor<InventoryAuditRecord> auditCaptor = ArgumentCaptor.forClass(InventoryAuditRecord.class);
        verify(auditRepository).insert(auditCaptor.capture());
        InventoryAuditRecord audit = auditCaptor.getValue();
        assertThat(audit.shopId()).isEqualTo(shopId);
        assertThat(audit.skuId()).isEqualTo(skuId);
        assertThat(audit.operation()).isEqualTo("ADJUST");
        assertThat(audit.reason()).isEqualTo("Restock");
        assertThat(audit.beforeSummaryJson()).contains("available_qty").contains("10").contains("version");
        assertThat(audit.afterSummaryJson()).contains("available_qty").contains("15").contains("version");

        verify(outboxService).enqueue(eq("INVENTORY_ITEM"), eq(skuId), eq(OutboxEventType.STOCK_SNAPSHOT_UPDATED), any());
        verify(outboxService).enqueue(eq("INVENTORY_ITEM"), eq(skuId), eq(OutboxEventType.INVENTORY_ADJUSTED), any());
        verify(idempotencyService).saveCompleted(eq("k-ok"), eq("ADJUST"), eq("SELLER:" + shopId), eq("hash-123"), eq(200), anyString(), eq(FIXED_NOW));
    }

    private static InventoryBalance balance(UUID skuId, UUID shopId, InventoryItemStatus status, long avail, long res, long ver) {
        return new InventoryBalance(
                UuidV7.generate(), skuId, UuidV7.generate(), shopId, "SKU-TEST",
                status, avail, res, ver, 1L, FIXED_NOW, FIXED_NOW
        );
    }
}