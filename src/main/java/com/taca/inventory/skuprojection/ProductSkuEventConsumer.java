package com.taca.inventory.skuprojection;

import com.taca.inventory.observability.trace.KafkaTracePropagator;
import com.taca.inventory.observability.trace.TraceContext;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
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
            topics = "${inventory.kafka.topics.product-events:product.events.v1}",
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
            ProductSkuEvent parsed = objectMapper.readValue(record.value(), ProductSkuEvent.class);
            String headerType = readHeader(record, "event_type");
            ProductSkuEvent effective = (parsed.eventType() == null || parsed.eventType().isBlank()) && headerType != null
                    ? new ProductSkuEvent(
                            headerType, parsed.skuId(), parsed.productId(),
                            parsed.shopId(), parsed.sellerSku(), parsed.status(), parsed.sourceVersion()
                    )
                    : parsed;
            projectionService.handleEvent(effective);
        } catch (Exception ex) {
            log.warn("Failed to process product SKU event error={}", ex.getClass().getSimpleName());
        } finally {
            TraceContext.set(previous);
        }
    }

    private static String readHeader(ConsumerRecord<String, String> record, String name) {
        Header h = record.headers().lastHeader(name);
        return (h != null && h.value() != null) ? new String(h.value(), StandardCharsets.UTF_8) : null;
    }
}