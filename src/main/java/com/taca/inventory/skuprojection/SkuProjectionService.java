package com.taca.inventory.skuprojection;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.uuid.UuidV7;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SkuProjectionService {

    private static final Logger log = LoggerFactory.getLogger(SkuProjectionService.class);

    public static final String EVENT_SKU_CREATED = "sku.created";
    public static final String EVENT_SKU_UPDATED = "sku.updated";
    public static final String EVENT_SKU_STATUS_CHANGED = "sku.status_changed";
    public static final String EVENT_PRODUCT_SKUS_UPDATED = "product.skus_updated";

    private final BalanceRepository balanceRepository;
    private final SkuProjectionRepository projectionRepository;
    private final Clock clock;

    @Autowired
    public SkuProjectionService(
            BalanceRepository balanceRepository,
            SkuProjectionRepository projectionRepository
    ) {
        this(balanceRepository, projectionRepository, Clock.systemUTC());
    }

    public SkuProjectionService(
            BalanceRepository balanceRepository,
            SkuProjectionRepository projectionRepository,
            Clock clock
    ) {
        this.balanceRepository = Objects.requireNonNull(balanceRepository, "balanceRepository must not be null");
        this.projectionRepository = Objects.requireNonNull(projectionRepository, "projectionRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public void handleEvent(ProductSkuEvent event) {
        if (event == null || event.skuId() == null || event.eventType() == null || event.eventType().isBlank()) {
            log.warn("Ignoring malformed ProductSkuEvent");
            return;
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String type = event.eventType().trim();

        switch (type) {
            case EVENT_SKU_CREATED -> insertIfAbsent(event, now);
            case EVENT_SKU_UPDATED, EVENT_SKU_STATUS_CHANGED -> updateIfNewer(event, type, now);
            case EVENT_PRODUCT_SKUS_UPDATED -> upsertSku(event, now);
            default -> log.debug("Ignoring unsupported product event_type={}", type);
        }
    }

    @Transactional
    public void handleProductSkusUpdated(List<ProductSkuEvent> skuEvents) {
        if (skuEvents == null || skuEvents.isEmpty()) {
            return;
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        for (ProductSkuEvent item : skuEvents) {
            if (item == null || item.skuId() == null) {
                log.warn("Ignoring malformed SKU item in product.skus_updated");
                continue;
            }
            upsertSku(item, now);
        }
    }

    private void upsertSku(ProductSkuEvent event, Instant now) {
        long sourceVersion = Math.max(1L, event.sourceVersion());
        if (event.productId() != null && event.shopId() != null) {
            int inserted = insertIfAbsent(event, now);
            if (inserted > 0) {
                return;
            }
        }
        int updated = projectionRepository.updateIfNewerVersion(
                event.skuId(),
                event.sellerSku(),
                event.status(),
                sourceVersion,
                now
        );
        if (updated == 0) {
            log.debug("Ignored stale/duplicate product.skus_updated for sku_id={} source_version={}",
                    event.skuId(), sourceVersion);
        }
    }

    private int insertIfAbsent(ProductSkuEvent event, Instant now) {
        if (event.productId() == null || event.shopId() == null) {
            log.warn("Ignoring sku insert missing product_id or shop_id for sku_id={}", event.skuId());
            return 0;
        }
        InventoryItemStatus status = event.status() != null ? event.status() : InventoryItemStatus.ACTIVE;
        String sellerSku = (event.sellerSku() != null && !event.sellerSku().isBlank())
                ? event.sellerSku()
                : "SKU-" + event.skuId().toString().substring(0, 8);
        long sourceVersion = Math.max(1L, event.sourceVersion());
        return balanceRepository.insertIfAbsent(new InventoryBalance(
                UuidV7.generate(),
                event.skuId(),
                event.productId(),
                event.shopId(),
                sellerSku,
                status,
                0L,
                0L,
                1L,
                sourceVersion,
                now,
                now
        ));
    }

    private void updateIfNewer(ProductSkuEvent event, String type, Instant now) {
        int updated = projectionRepository.updateIfNewerVersion(
                event.skuId(),
                event.sellerSku(),
                event.status(),
                event.sourceVersion(),
                now
        );
        if (updated == 0) {
            log.debug("Ignored stale/duplicate {} for sku_id={} source_version={}",
                    type, event.skuId(), event.sourceVersion());
        }
    }
}
