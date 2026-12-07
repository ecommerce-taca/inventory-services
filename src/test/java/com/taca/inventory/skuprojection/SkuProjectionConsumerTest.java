package com.taca.inventory.skuprojection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.uuid.UuidV7;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SkuProjectionConsumerTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T15:30:00Z");

    private BalanceRepository balanceRepository;
    private SkuProjectionRepository projectionRepository;
    private SkuProjectionService service;

    @BeforeEach
    void setUp() {
        balanceRepository = mock(BalanceRepository.class);
        projectionRepository = mock(SkuProjectionRepository.class);
        service = new SkuProjectionService(
                balanceRepository,
                projectionRepository,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC)
        );
    }

    @Test
    void iInt01_skuCreatedInsertsZeroBalanceIdempotently() {
        UUID skuId = UuidV7.generate();
        UUID productId = UuidV7.generate();
        UUID shopId = UuidV7.generate();
        ProductSkuEvent event = new ProductSkuEvent(
                "sku.created", skuId, productId, shopId, "TEE-BLK-M", InventoryItemStatus.ACTIVE, 1L
        );

        service.handleEvent(event);

        ArgumentCaptor<InventoryBalance> captor = ArgumentCaptor.forClass(InventoryBalance.class);
        verify(balanceRepository).insertIfAbsent(captor.capture());
        InventoryBalance inserted = captor.getValue();
        assertThat(inserted.skuId()).isEqualTo(skuId);
        assertThat(inserted.qtyAvailable()).isZero();
        assertThat(inserted.qtyReserved()).isZero();
        assertThat(inserted.version()).isEqualTo(1L);
        assertThat(inserted.sourceVersion()).isEqualTo(1L);
    }

    @Test
    void iInt01_skuStatusChangedUpdatesOnlyWhenSourceVersionIsNewer() {
        UUID skuId = UuidV7.generate();
        when(projectionRepository.updateIfNewerVersion(skuId, null, InventoryItemStatus.DISABLED, 3L, FIXED_NOW))
                .thenReturn(1);
        when(projectionRepository.updateIfNewerVersion(skuId, null, InventoryItemStatus.ACTIVE, 2L, FIXED_NOW))
                .thenReturn(0);

        service.handleEvent(new ProductSkuEvent("sku.status_changed", skuId, null, null, null, InventoryItemStatus.DISABLED, 3L));
        service.handleEvent(new ProductSkuEvent("sku.status_changed", skuId, null, null, null, InventoryItemStatus.ACTIVE, 2L));

        verify(projectionRepository).updateIfNewerVersion(eq(skuId), any(), eq(InventoryItemStatus.DISABLED), eq(3L), eq(FIXED_NOW));
        verify(projectionRepository).updateIfNewerVersion(eq(skuId), any(), eq(InventoryItemStatus.ACTIVE), eq(2L), eq(FIXED_NOW));
    }

    @Test
    void bug059_productSkusUpdated_insertsNewSkusAndUpdatesExistingToDisabled() {
        UUID newSkuId = UuidV7.generate();
        UUID existingSkuId = UuidV7.generate();
        UUID productId = UuidV7.generate();
        UUID shopId = UuidV7.generate();

        when(balanceRepository.insertIfAbsent(any(InventoryBalance.class))).thenAnswer(inv -> {
            InventoryBalance b = inv.getArgument(0);
            return b.skuId().equals(newSkuId) ? 1 : 0;
        });
        when(projectionRepository.updateIfNewerVersion(existingSkuId, "TEE-OLD", InventoryItemStatus.DISABLED, 4L, FIXED_NOW))
                .thenReturn(1);

        service.handleProductSkusUpdated(java.util.List.of(
                new ProductSkuEvent("product.skus_updated", newSkuId, productId, shopId, "TEE-NEW", InventoryItemStatus.ACTIVE, 4L),
                new ProductSkuEvent("product.skus_updated", existingSkuId, productId, shopId, "TEE-OLD", InventoryItemStatus.DISABLED, 4L)
        ));

        verify(projectionRepository).updateIfNewerVersion(existingSkuId, "TEE-OLD", InventoryItemStatus.DISABLED, 4L, FIXED_NOW);
    }

    @Test
    void bug059_mapStatus_mapsCatalogInactiveAndDraftToDisabled() {
        assertThat(ProductSkuEvent.mapStatus("ACTIVE")).isEqualTo(InventoryItemStatus.ACTIVE);
        assertThat(ProductSkuEvent.mapStatus("INACTIVE")).isEqualTo(InventoryItemStatus.DISABLED);
        assertThat(ProductSkuEvent.mapStatus("DRAFT")).isEqualTo(InventoryItemStatus.DISABLED);
        assertThat(ProductSkuEvent.mapStatus("DISABLED")).isEqualTo(InventoryItemStatus.DISABLED);
        assertThat(ProductSkuEvent.mapStatus("ARCHIVED")).isEqualTo(InventoryItemStatus.ARCHIVED);
    }
}