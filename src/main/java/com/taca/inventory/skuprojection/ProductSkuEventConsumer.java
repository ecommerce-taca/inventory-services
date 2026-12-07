package com.taca.inventory.skuprojection;

import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.observability.trace.KafkaTracePropagator;
import com.taca.inventory.observability.trace.TraceContext;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class ProductSkuEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(ProductSkuEventConsumer.class);

    private final SkuProjectionService projectionService;
    private final KafkaTracePropagator tracePropagator;
    private final ObjectMapper objectMapper;

    public ProductSkuEventConsumer(
            SkuProjectionService projectionService,
            KafkaTracePropagator tracePropagator,
            ObjectMapper objectMapper
    ) {
        this.projectionService = Objects.requireNonNull(projectionService, "projectionService must not be null");
        this.tracePropagator = Objects.requireNonNull(tracePropagator, "tracePropagator must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @KafkaListener(
            topics = {
                    "${inventory.kafka.topics.product-events:product.events.v1}",
                    "${inventory.kafka.topics.sku-events:sku.events.v1}"
            },
            groupId = "${spring.kafka.consumer.group-id:inventory-service-group}"
    )
    public void onMessage(ConsumerRecord<String, String> record) {
        if (record == null || record.value() == null || record.value().isBlank()) {
            return;
        }
        TraceContext previous = TraceContext.current();
        TraceContext extracted = tracePropagator.extract(record.headers());
        TraceContext.set(extracted);
        try {
            Map<String, Object> root = readMap(record.value());
            if (root == null) {
                log.warn("Ignoring non-object product SKU event");
                return;
            }

            Map<String, Object> payload = extractPayload(root);
            String eventType = resolveEventType(root, payload, record);
            if (eventType == null || eventType.isBlank()) {
                log.warn("Ignoring product SKU event without event_type");
                return;
            }

            long envelopeVersion = Math.max(
                    readVersion(root),
                    readVersion(payload)
            );

            if (SkuProjectionService.EVENT_PRODUCT_SKUS_UPDATED.equals(eventType)) {
                List<ProductSkuEvent> batch = parseProductSkusUpdated(payload, envelopeVersion);
                projectionService.handleProductSkusUpdated(batch);
                return;
            }

            ProductSkuEvent single = parseSingleSkuEvent(eventType, payload, envelopeVersion);
            projectionService.handleEvent(single);
        } catch (Exception ex) {
            log.warn("Failed to process product SKU event error={}", ex.getClass().getSimpleName());
        } finally {
            TraceContext.set(previous);
        }
    }

    private List<ProductSkuEvent> parseProductSkusUpdated(Map<String, Object> payload, long envelopeVersion) {
        List<ProductSkuEvent> result = new ArrayList<>();
        Object rawSkus = payload.get("skus");
        if (!(rawSkus instanceof List<?> skuList)) {
            return result;
        }

        UUID defaultProductId = parseUuid(payload.get("product_id"));
        UUID defaultShopId = parseUuid(payload.get("shop_id"));

        for (Object entry : skuList) {
            if (!(entry instanceof Map<?, ?> rawMap)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> skuMap = (Map<String, Object>) rawMap;
            UUID skuId = firstUuid(skuMap.get("sku_id"), skuMap.get("_id"), skuMap.get("id"));
            UUID productId = firstUuid(skuMap.get("product_id"), defaultProductId);
            UUID shopId = firstUuid(skuMap.get("shop_id"), defaultShopId);
            String sellerSku = asString(skuMap.get("seller_sku"));
            InventoryItemStatus status = ProductSkuEvent.mapStatus(asString(skuMap.get("status")));
            long sourceVersion = Math.max(envelopeVersion, readVersion(skuMap));

            result.add(new ProductSkuEvent(
                    SkuProjectionService.EVENT_PRODUCT_SKUS_UPDATED,
                    skuId,
                    productId,
                    shopId,
                    sellerSku,
                    status,
                    sourceVersion
            ));
        }
        return result;
    }

    private ProductSkuEvent parseSingleSkuEvent(String eventType, Map<String, Object> payload, long envelopeVersion) {
        UUID skuId = firstUuid(payload.get("sku_id"), payload.get("_id"), payload.get("id"));
        UUID productId = parseUuid(payload.get("product_id"));
        UUID shopId = parseUuid(payload.get("shop_id"));
        String sellerSku = asString(payload.get("seller_sku"));
        InventoryItemStatus status = ProductSkuEvent.mapStatus(asString(payload.get("status")));
        long sourceVersion = Math.max(envelopeVersion, readVersion(payload));

        return new ProductSkuEvent(
                eventType,
                skuId,
                productId,
                shopId,
                sellerSku,
                status,
                sourceVersion
        );
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(String json) {
        Object parsed = objectMapper.readValue(json, Map.class);
        return (parsed instanceof Map<?, ?> map) ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractPayload(Map<String, Object> root) {
        Object rawPayload = root.get("payload");
        if (rawPayload instanceof Map<?, ?> payloadMap) {
            return (Map<String, Object>) payloadMap;
        }
        if (rawPayload instanceof String payloadStr && !payloadStr.isBlank()) {
            Map<String, Object> parsed = readMap(payloadStr);
            if (parsed != null) {
                return parsed;
            }
        }
        return root;
    }

    private static String resolveEventType(
            Map<String, Object> root,
            Map<String, Object> payload,
            ConsumerRecord<String, String> record
    ) {
        String type = firstNonBlank(
                asString(root.get("event_type")),
                asString(root.get("eventType")),
                asString(payload.get("event_type")),
                asString(payload.get("eventType")),
                readHeader(record, "event_type"),
                readHeader(record, "eventType")
        );
        return type != null ? type.trim() : null;
    }

    private static long readVersion(Map<String, Object> map) {
        if (map == null) {
            return 0L;
        }
        long sourceVersion = parseLong(map.get("source_version"), 0L);
        long version = parseLong(map.get("version"), 0L);
        return Math.max(sourceVersion, version);
    }

    private static long parseLong(Object value, long defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private static UUID firstUuid(Object... candidates) {
        for (Object c : candidates) {
            UUID parsed = parseUuid(c);
            if (parsed != null) {
                return parsed;
            }
        }
        return null;
    }

    private static UUID parseUuid(Object value) {
        if (value instanceof UUID u) {
            return u;
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return UUID.fromString(s.trim());
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String asString(Object value) {
        return value != null ? String.valueOf(value) : null;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    private static String readHeader(ConsumerRecord<String, String> record, String name) {
        Header h = record.headers().lastHeader(name);
        return (h != null && h.value() != null) ? new String(h.value(), StandardCharsets.UTF_8) : null;
    }
}
