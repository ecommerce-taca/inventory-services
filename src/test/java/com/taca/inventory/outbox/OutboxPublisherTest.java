package com.taca.inventory.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.observability.metrics.InventoryMetrics;
import com.taca.inventory.observability.trace.KafkaTracePropagator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

class OutboxPublisherTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T15:30:00Z");

    private OutboxRepository outboxRepository;
    private KafkaTemplate<String, String> kafkaTemplate;
    private KafkaTracePropagator tracePropagator;
    private OutboxProperties properties;
    private List<Long> sleepCalls;
    private OutboxPublisher publisher;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        outboxRepository = mock(OutboxRepository.class);
        kafkaTemplate = mock(KafkaTemplate.class);
        tracePropagator = new KafkaTracePropagator();
        properties = new OutboxProperties(true, "inventory.events.v1", "inventory.events.v1.dlq", 1000L, 100, 3, 2000L, 5000L);
        sleepCalls = new ArrayList<>();
        publisher = new OutboxPublisher(
                outboxRepository,
                kafkaTemplate,
                tracePropagator,
                properties,
                new InventoryMetrics(new SimpleMeterRegistry()),
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC),
                sleepCalls::add
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishPendingBatch_propagatesW3cTraceHeadersAndMarksPublished() {
        UUID aggId = UuidV7.generate();
        UUID outboxId = UuidV7.generate();
        OutboxEventRow row = new OutboxEventRow(
                outboxId,
                "RESERVATION",
                aggId,
                OutboxEventType.RESERVATION_CREATED,
                "inventory.events.v1",
                "{}",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "congo=t61rcWkgMzE",
                "req-trace-1",
                0,
                FIXED_NOW.minusSeconds(5)
        );
        when(outboxRepository.findPendingBatch(100)).thenReturn(List.of(row));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        int published = publisher.publishPendingBatch();

        assertThat(published).isEqualTo(1);
        assertThat(sleepCalls).isEmpty();
        verify(outboxRepository).markPublished(outboxId, 1, FIXED_NOW);

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        ProducerRecord<String, String> sent = captor.getValue();
        assertThat(sent.topic()).isEqualTo("inventory.events.v1");
        assertThat(sent.key()).isEqualTo(aggId.toString());
        assertThat(new String(sent.headers().lastHeader("event_type").value(), StandardCharsets.UTF_8))
                .isEqualTo(OutboxEventType.RESERVATION_CREATED);
        assertThat(new String(sent.headers().lastHeader("event_id").value(), StandardCharsets.UTF_8))
                .isEqualTo(outboxId.toString());
        assertThat(new String(sent.headers().lastHeader("traceparent").value(), StandardCharsets.UTF_8))
                .startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-").endsWith("-01");
        assertThat(new String(sent.headers().lastHeader("tracestate").value(), StandardCharsets.UTF_8))
                .isEqualTo("congo=t61rcWkgMzE");
        assertThat(new String(sent.headers().lastHeader("X-Request-ID").value(), StandardCharsets.UTF_8))
                .isEqualTo("req-trace-1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishPendingBatch_retries3TimesWith2sBackoffThenMovesToDlqEvenIfDlqSendFails() {
        UUID outboxId = UuidV7.generate();
        UUID aggId = UuidV7.generate();
        OutboxEventRow row = new OutboxEventRow(
                outboxId,
                "INVENTORY_ITEM",
                aggId,
                OutboxEventType.STOCK_SNAPSHOT_UPDATED,
                "inventory.events.v1",
                "{}",
                null,
                null,
                "req-fail-1",
                0,
                FIXED_NOW.minusSeconds(10)
        );
        when(outboxRepository.findPendingBatch(100)).thenReturn(List.of(row));
        CompletableFuture<SendResult<String, String>> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("Kafka broker unavailable: " + "x".repeat(1200)));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failed);

        int published = publisher.publishPendingBatch();

        assertThat(published).isZero();
        assertThat(sleepCalls).containsExactly(2000L, 2000L);
        verify(outboxRepository).recordAttemptFailure(eq(outboxId), eq(1), any(), isNull());
        verify(outboxRepository).recordAttemptFailure(eq(outboxId), eq(2), any(), isNull());
        ArgumentCaptor<String> errCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxRepository).recordAttemptFailure(eq(outboxId), eq(3), errCaptor.capture(), eq(FIXED_NOW));
        assertThat(errCaptor.getValue().length()).isLessThanOrEqualTo(1000);
        // 3 primary attempts + 1 best-effort DLQ publish
        verify(kafkaTemplate, times(4)).send(any(ProducerRecord.class));
    }
}
