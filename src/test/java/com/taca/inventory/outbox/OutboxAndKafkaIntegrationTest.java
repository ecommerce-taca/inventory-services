package com.taca.inventory.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidBinaryCodec;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.RecordMovementCommand;
import com.taca.inventory.movement.StockAdjustmentSource;
import com.taca.inventory.observability.metrics.InventoryMetrics;
import com.taca.inventory.observability.trace.KafkaTracePropagator;
import com.taca.inventory.reservation.OrderCancelledConsumer;
import com.taca.inventory.reservation.ReservationRepository;
import com.taca.inventory.reservation.ReservationService;
import com.taca.inventory.reservation.ReservationStatus;
import com.taca.inventory.reservation.dto.CommitReservationRequest;
import com.taca.inventory.reservation.dto.ReserveItemRequest;
import com.taca.inventory.reservation.dto.ReserveRequest;
import com.taca.inventory.reservation.dto.ReserveResponse;
import com.taca.inventory.skuprojection.ProductSkuEventConsumer;
import com.taca.inventory.support.AbstractMySqlIntegrationTest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;

@EmbeddedKafka(
        partitions = 1,
        topics = {"inventory.events.v1", "inventory.events.v1.dlq", "product.events.v1", "sku.events.v1", "order.events.v1"}
)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "spring.kafka.listener.auto-startup=false"
})
class OutboxAndKafkaIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired private EmbeddedKafkaBroker embeddedKafka;
    @Autowired private OutboxRepository outboxRepository;
    @Autowired private OutboxPublisher outboxPublisher;
    @Autowired private KafkaTracePropagator tracePropagator;
    @Autowired private InventoryMetrics inventoryMetrics;
    @Autowired private BalanceRepository balanceRepository;
    @Autowired private MovementService movementService;
    @Autowired private ReservationService reservationService;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private ProductSkuEventConsumer productSkuEventConsumer;
    @Autowired private OrderCancelledConsumer orderCancelledConsumer;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void iInt01_skuLifecycleEvents_areIdempotentAndIgnoreStaleSourceVersions() throws Exception {
        UUID skuId = UuidV7.generate();
        UUID productId = UuidV7.generate();
        UUID shopId = UuidV7.generate();

        String createdJson = objectMapper.writeValueAsString(Map.of(
                "event_type", "sku.created",
                "sku_id", skuId,
                "product_id", productId,
                "shop_id", shopId,
                "seller_sku", "TEE-V1",
                "status", "ACTIVE",
                "source_version", 1
        ));
        productSkuEventConsumer.onMessage(new ConsumerRecord<>("product.events.v1", 0, 0L, skuId.toString(), createdJson));
        productSkuEventConsumer.onMessage(new ConsumerRecord<>("product.events.v1", 0, 1L, skuId.toString(), createdJson));

        String statusV3 = objectMapper.writeValueAsString(Map.of(
                "event_type", "sku.status_changed",
                "sku_id", skuId,
                "status", "DISABLED",
                "source_version", 3
        ));
        String staleV2 = objectMapper.writeValueAsString(Map.of(
                "event_type", "sku.status_changed",
                "sku_id", skuId,
                "status", "ACTIVE",
                "source_version", 2
        ));
        productSkuEventConsumer.onMessage(new ConsumerRecord<>("product.events.v1", 0, 2L, skuId.toString(), statusV3));
        productSkuEventConsumer.onMessage(new ConsumerRecord<>("product.events.v1", 0, 3L, skuId.toString(), staleV2));

        InventoryBalance loaded = balanceRepository.findBySkuId(skuId).orElseThrow();
        assertThat(loaded.status()).isEqualTo(InventoryItemStatus.DISABLED);
        assertThat(loaded.sourceVersion()).isEqualTo(3L);
        assertThat(loaded.qtyAvailable()).isZero();
        assertThat(loaded.qtyReserved()).isZero();
    }

    @Test
    void bug059_debeziumEnvelopedProductSkusUpdated_syncsNewAndDeactivatedSkus() throws Exception {
        UUID skuKeep = UuidV7.generate();
        UUID skuRemoved = UuidV7.generate();
        UUID productId = UuidV7.generate();
        UUID shopId = UuidV7.generate();

        String v2Envelope = objectMapper.writeValueAsString(Map.of(
                "event_type", "product.skus_updated",
                "version", 2,
                "schema_version", 1,
                "aggregate_type", "PRODUCT",
                "payload", Map.of(
                        "product_id", productId.toString(),
                        "shop_id", shopId.toString(),
                        "version", 2,
                        "skus", List.of(
                                Map.of("sku_id", skuKeep.toString(), "seller_sku", "KEEP-01", "status", "ACTIVE", "version", 1),
                                Map.of("sku_id", skuRemoved.toString(), "seller_sku", "REM-01", "status", "ACTIVE", "version", 1)
                        )
                )
        ));
        productSkuEventConsumer.onMessage(new ConsumerRecord<>("product.events.v1", 0, 10L, productId.toString(), v2Envelope));

        InventoryBalance keepBal = balanceRepository.findBySkuId(skuKeep).orElseThrow();
        InventoryBalance remBal = balanceRepository.findBySkuId(skuRemoved).orElseThrow();
        assertThat(keepBal.status()).isEqualTo(InventoryItemStatus.ACTIVE);
        assertThat(keepBal.sellerSku()).isEqualTo("KEEP-01");
        assertThat(keepBal.sourceVersion()).isEqualTo(2L);
        assertThat(remBal.status()).isEqualTo(InventoryItemStatus.ACTIVE);
        assertThat(remBal.sourceVersion()).isEqualTo(2L);

        // Next product.skus_updated (version 3) marks removed SKU as INACTIVE (BUG-060 payload)
        String v3PayloadJson = objectMapper.writeValueAsString(Map.of(
                "product_id", productId.toString(),
                "shop_id", shopId.toString(),
                "version", 3,
                "skus", List.of(
                        Map.of("sku_id", skuKeep.toString(), "seller_sku", "KEEP-01-RENAMED", "status", "ACTIVE", "version", 1),
                        Map.of("sku_id", skuRemoved.toString(), "seller_sku", "REM-01", "status", "INACTIVE", "version", 1)
                )
        ));
        // Also test Debezium stringified payload format
        String v3EnvelopeStringPayload = objectMapper.writeValueAsString(Map.of(
                "event_type", "product.skus_updated",
                "version", 3,
                "payload", v3PayloadJson
        ));
        productSkuEventConsumer.onMessage(new ConsumerRecord<>("product.events.v1", 0, 11L, productId.toString(), v3EnvelopeStringPayload));

        // Stale v2 re-delivery must be ignored
        productSkuEventConsumer.onMessage(new ConsumerRecord<>("product.events.v1", 0, 12L, productId.toString(), v2Envelope));

        InventoryBalance keepAfter = balanceRepository.findBySkuId(skuKeep).orElseThrow();
        InventoryBalance remAfter = balanceRepository.findBySkuId(skuRemoved).orElseThrow();
        assertThat(keepAfter.sellerSku()).isEqualTo("KEEP-01-RENAMED");
        assertThat(keepAfter.status()).isEqualTo(InventoryItemStatus.ACTIVE);
        assertThat(keepAfter.sourceVersion()).isEqualTo(3L);
        assertThat(remAfter.status()).isEqualTo(InventoryItemStatus.DISABLED);
        assertThat(remAfter.sourceVersion()).isEqualTo(3L);

        // Bulk-import enveloped sku.created on sku.events.v1
        UUID importedSkuId = UuidV7.generate();
        String importedEnvelope = objectMapper.writeValueAsString(Map.of(
                "event_type", "sku.created",
                "version", 1,
                "payload", Map.of(
                        "sku_id", importedSkuId.toString(),
                        "product_id", productId.toString(),
                        "shop_id", shopId.toString(),
                        "seller_sku", "IMP-01",
                        "status", "ACTIVE"
                )
        ));
        productSkuEventConsumer.onMessage(new ConsumerRecord<>("sku.events.v1", 0, 0L, importedSkuId.toString(), importedEnvelope));
        InventoryBalance importedBal = balanceRepository.findBySkuId(importedSkuId).orElseThrow();
        assertThat(importedBal.sellerSku()).isEqualTo("IMP-01");
        assertThat(importedBal.status()).isEqualTo(InventoryItemStatus.ACTIVE);
    }

    @Test
    void iInt03_outboxPublishesToKafkaAndMovesBrokerFailuresToDlqWithoutMutatingBalance() throws Exception {
        UUID skuId = UuidV7.generate();
        UUID shopId = UuidV7.generate();
        seedSku(skuId, shopId, 10L);

        ReserveResponse res = reservationService.reserve(
                "idem-outbox-" + UuidV7.generate(),
                "INTERNAL",
                new ReserveRequest(UuidV7.generate(), null, List.of(new ReserveItemRequest(skuId, 2L)))
        );

        int published = outboxPublisher.publishPendingBatch();
        assertThat(published).isGreaterThanOrEqualTo(2);

        Map<String, Object> consumerProps = KafkaTestUtils.consumerProps(
                embeddedKafka,
                "outbox-it-group-" + UuidV7.generate(),
                true
        );
        consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<>(
                consumerProps, new StringDeserializer(), new StringDeserializer()).createConsumer()) {
            embeddedKafka.consumeFromAnEmbeddedTopic(consumer, "inventory.events.v1");
            List<ConsumerRecord<String, String>> records = new ArrayList<>();
            KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(5)).forEach(records::add);
            assertThat(records).isNotEmpty();
            boolean hasReservationCreated = records.stream().anyMatch(r ->
                    res.reservationId().toString().equals(r.key())
                            && r.headers().lastHeader("event_type") != null
                            && OutboxEventType.RESERVATION_CREATED.equals(
                                    new String(r.headers().lastHeader("event_type").value(), StandardCharsets.UTF_8))
                            && r.headers().lastHeader("traceparent") != null
                            && r.headers().lastHeader("X-Request-ID") != null
            );
            assertThat(hasReservationCreated).isTrue();
        }

        // Now test Kafka failure after DB commit -> retry 3 -> DLQ without touching balance
        ReserveResponse res2 = reservationService.reserve(
                "idem-outbox-dlq-" + UuidV7.generate(),
                "INTERNAL",
                new ReserveRequest(UuidV7.generate(), null, List.of(new ReserveItemRequest(skuId, 3L)))
        );

        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> failingTemplate = mock(KafkaTemplate.class);
        when(failingTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Broker down")));

        OutboxPublisher failingPublisher = new OutboxPublisher(
                outboxRepository,
                failingTemplate,
                tracePropagator,
                new OutboxProperties(true, "inventory.events.v1", "inventory.events.v1.dlq", 1000L, 100, 3, 1L, 1000L),
                inventoryMetrics,
                Clock.systemUTC(),
                ms -> {}
        );

        int publishedOnFail = failingPublisher.publishPendingBatch();
        assertThat(publishedOnFail).isZero();

        Map<String, Object> dlqRow = jdbcTemplate.queryForMap(
                "SELECT attempt_count, last_error, dlq_at, published_at FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
                UuidBinaryCodec.toBytes(res2.reservationId()),
                OutboxEventType.RESERVATION_CREATED
        );
        assertThat(((Number) dlqRow.get("attempt_count")).intValue()).isEqualTo(3);
        assertThat((String) dlqRow.get("last_error")).contains("Broker down");
        assertThat(dlqRow.get("dlq_at")).isNotNull();
        assertThat(dlqRow.get("published_at")).isNull();

        InventoryBalance bal = balanceRepository.findBySkuId(skuId).orElseThrow();
        assertThat(bal.qtyAvailable()).isEqualTo(5L);
        assertThat(bal.qtyReserved()).isEqualTo(5L);
        assertThat(movementService.reconcileBalance(bal).matched()).isTrue();
    }

    @Test
    void iInt05_orderCancelledConsumer_isIdempotentAndNeverProducesNegativeReserved() throws Exception {
        UUID skuId = UuidV7.generate();
        UUID shopId = UuidV7.generate();
        UUID orderId = UuidV7.generate();
        seedSku(skuId, shopId, 20L);

        ReserveResponse res = reservationService.reserve(
                "idem-oc-" + UuidV7.generate(),
                "INTERNAL",
                new ReserveRequest(UuidV7.generate(), null, List.of(new ReserveItemRequest(skuId, 5L)))
        );
        reservationService.commit(
                res.reservationId(),
                "idem-oc-commit-" + UuidV7.generate(),
                "INTERNAL",
                new CommitReservationRequest(orderId, "paid")
        );

        String cancelJson = objectMapper.writeValueAsString(Map.of(
                "event_type", "order.cancelled",
                "order_id", orderId,
                "reason", "buyer_cancelled_after_payment"
        ));
        // Duplicate deliveries
        orderCancelledConsumer.onMessage(new ConsumerRecord<>("order.events.v1", 0, 0L, orderId.toString(), cancelJson));
        orderCancelledConsumer.onMessage(new ConsumerRecord<>("order.events.v1", 0, 1L, orderId.toString(), cancelJson));

        InventoryBalance bal = balanceRepository.findBySkuId(skuId).orElseThrow();
        assertThat(bal.qtyAvailable()).isEqualTo(20L);
        assertThat(bal.qtyReserved()).isZero();
        assertThat(movementService.reconcileBalance(bal).matched()).isTrue();
        assertThat(reservationRepository.findById(res.reservationId()).orElseThrow().status())
                .isEqualTo(ReservationStatus.RELEASED);
    }

    @Test
    void zeroOversellGate_30ConcurrentThreadsCompeteFor10Units() throws Exception {
        UUID skuId = UuidV7.generate();
        UUID shopId = UuidV7.generate();
        seedSku(skuId, shopId, 10L);

        int threads = 30;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger rejections = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(10, TimeUnit.SECONDS);
                        reservationService.reserve(
                                "idem-gate-" + idx + "-" + UuidV7.generate(),
                                "INTERNAL",
                                new ReserveRequest(UuidV7.generate(), null, List.of(new ReserveItemRequest(skuId, 1L)))
                        );
                        successes.incrementAndGet();
                    } catch (InventoryException ex) {
                        rejections.incrementAndGet();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(successes.get()).isEqualTo(10);
        assertThat(rejections.get()).isEqualTo(20);
        InventoryBalance bal = balanceRepository.findBySkuId(skuId).orElseThrow();
        assertThat(bal.qtyAvailable()).isZero();
        assertThat(bal.qtyReserved()).isEqualTo(10L);
        assertThat(movementService.reconcileBalance(bal).matched()).isTrue();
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