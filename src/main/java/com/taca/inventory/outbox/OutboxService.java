package com.taca.inventory.outbox;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.observability.trace.TraceContext;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class OutboxService {

    public static final String DEFAULT_TOPIC = "inventory.events.v1";

    private final OutboxRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public OutboxService(OutboxRepository repository, ObjectMapper objectMapper) {
        this(repository, objectMapper, Clock.systemUTC());
    }

    public OutboxService(OutboxRepository repository, ObjectMapper objectMapper, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueue(String aggregateType, UUID aggregateId, String eventType, Object payload) {
        if (aggregateType == null || aggregateType.isBlank()) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "aggregateType must not be blank");
        }
        if (aggregateId == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "aggregateId must not be null");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "eventType must not be blank");
        }
        if (payload == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "payload must not be null");
        }

        TraceContext ctx = TraceContext.current();
        String traceparent = null;
        String tracestate = null;
        String requestId = null;
        if (ctx != null) {
            if (ctx.traceId() != null && ctx.spanId() != null) {
                String flags = ctx.traceFlags() != null ? ctx.traceFlags() : "01";
                traceparent = "00-" + ctx.traceId() + "-" + ctx.spanId() + "-" + flags;
            }
            tracestate = ctx.tracestate();
            requestId = ctx.requestId();
        }

        UUID eventId = UuidV7.generate();
        Instant occurredAt = clock.instant();
        String serializedPayload = objectMapper.writeValueAsString(payload);

        OutboxEvent event = new OutboxEvent(
                eventId,
                aggregateType,
                aggregateId,
                eventType,
                DEFAULT_TOPIC,
                serializedPayload,
                traceparent,
                tracestate,
                requestId,
                occurredAt
        );
        repository.insert(event);
        return eventId;
    }
}
