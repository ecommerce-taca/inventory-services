package com.taca.inventory.outbox;

import com.taca.inventory.common.uuid.UuidBinaryCodec;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxRepository {

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public OutboxRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(OutboxEvent event) {
        String sql = """
                INSERT INTO outbox_events (
                    id, aggregate_type, aggregate_id, event_type, topic,
                    payload, traceparent, tracestate, request_id, occurred_at
                ) VALUES (
                    :id, :aggregateType, :aggregateId, :eventType, :topic,
                    CAST(:payload AS JSON), :traceparent, :tracestate, :requestId, :occurredAt
                )
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(event.id()), Types.BINARY)
                .addValue("aggregateType", event.aggregateType(), Types.VARCHAR)
                .addValue("aggregateId", UuidBinaryCodec.toBytes(event.aggregateId()), Types.BINARY)
                .addValue("eventType", event.eventType(), Types.VARCHAR)
                .addValue("topic", event.topic(), Types.VARCHAR)
                .addValue("payload", event.payload(), Types.VARCHAR)
                .addValue("traceparent", event.traceparent(), Types.VARCHAR)
                .addValue("tracestate", event.tracestate(), Types.VARCHAR)
                .addValue("requestId", event.requestId(), Types.VARCHAR)
                .addValue("occurredAt", LocalDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC));
        jdbcTemplate.update(sql, params);
    }
}
