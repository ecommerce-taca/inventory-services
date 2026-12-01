package com.taca.inventory.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

import com.taca.inventory.observability.trace.TraceContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
class OutboxServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    @Mock
    private OutboxRepository repository;

    private OutboxService service;

    @BeforeEach
    void setUp() {
        TraceContext.clear();
        ObjectMapper objectMapper = JsonMapper.builder().build();
        service = new OutboxService(repository, objectMapper, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void enqueue_serializesPayloadAndPropagatesTraceContext() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String spanId = "00f067aa0ba902b7";
        TraceContext.set(new TraceContext(traceId, spanId, "01", "congo=t61rcWkgMzE", "req-9988"));

        UUID aggregateId = UUID.fromString("33333333-3333-3333-3333-333333333333");
        UUID eventId = service.enqueue(
                "RESERVATION", aggregateId, OutboxEventType.RESERVATION_CREATED, Map.of("qty", 3)
        );

        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(repository).insert(captor.capture());

        OutboxEvent inserted = captor.getValue();
        assertThat(eventId).isEqualTo(inserted.id());
        assertThat(inserted.topic()).isEqualTo(OutboxService.DEFAULT_TOPIC);
        assertThat(inserted.traceparent()).isEqualTo("00-" + traceId + "-" + spanId + "-01");
        assertThat(inserted.tracestate()).isEqualTo("congo=t61rcWkgMzE");
        assertThat(inserted.requestId()).isEqualTo("req-9988");
        assertThat(inserted.occurredAt()).isEqualTo(NOW);
        assertThat(inserted.payload()).contains(":3");
    }

    @Test
    void enqueue_leavesTraceHeadersNullWhenNoActiveTraceContext() {
        UUID aggregateId = UUID.fromString("44444444-4444-4444-4444-444444444444");
        service.enqueue("RESERVATION", aggregateId, OutboxEventType.RESERVATION_RELEASED, Map.of("reason", "cancelled"));

        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(repository).insert(captor.capture());

        assertThat(captor.getValue().traceparent()).isNull();
        assertThat(captor.getValue().tracestate()).isNull();
        assertThat(captor.getValue().requestId()).isNull();
    }
}
