package com.taca.inventory.outbox;

import com.taca.inventory.common.uuid.UuidBinaryCodec;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxRepository {

    private static final RowMapper<OutboxEventRow> ROW_MAPPER = OutboxRepository::mapRow;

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
                .addValue("occurredAt", toUtcDateTime(event.occurredAt()));
        jdbcTemplate.update(sql, params);
    }

    public List<OutboxEventRow> findPendingBatch(int batchSize) {
        String sql = """
                SELECT id, aggregate_type, aggregate_id, event_type, topic,
                       payload, traceparent, tracestate, request_id,
                       attempt_count, occurred_at
                FROM outbox_events
                WHERE published_at IS NULL
                  AND dlq_at IS NULL
                ORDER BY occurred_at ASC, id ASC
                LIMIT :batchSize
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("batchSize", batchSize, Types.INTEGER);
        return jdbcTemplate.query(sql, params, ROW_MAPPER);
    }

    public int markPublished(UUID id, int attemptCount, Instant publishedAt) {
        String sql = """
                UPDATE outbox_events
                SET published_at = :publishedAt,
                    attempt_count = :attemptCount,
                    last_error = NULL
                WHERE id = :id
                  AND published_at IS NULL
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(id), Types.BINARY)
                .addValue("attemptCount", attemptCount, Types.INTEGER)
                .addValue("publishedAt", toUtcDateTime(publishedAt));
        return jdbcTemplate.update(sql, params);
    }

    public int recordAttemptFailure(UUID id, int attemptCount, String lastError, Instant dlqAt) {
        String sql = """
                UPDATE outbox_events
                SET attempt_count = :attemptCount,
                    last_error = :lastError,
                    dlq_at = :dlqAt
                WHERE id = :id
                  AND published_at IS NULL
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(id), Types.BINARY)
                .addValue("attemptCount", attemptCount, Types.INTEGER)
                .addValue("lastError", lastError, Types.VARCHAR)
                .addValue("dlqAt", toUtcDateTime(dlqAt));
        return jdbcTemplate.update(sql, params);
    }

    private static OutboxEventRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new OutboxEventRow(
                UuidBinaryCodec.fromBytes(rs.getBytes("id")),
                rs.getString("aggregate_type"),
                UuidBinaryCodec.fromBytes(rs.getBytes("aggregate_id")),
                rs.getString("event_type"),
                rs.getString("topic"),
                rs.getString("payload"),
                rs.getString("traceparent"),
                rs.getString("tracestate"),
                rs.getString("request_id"),
                rs.getInt("attempt_count"),
                readUtcInstant(rs, "occurred_at")
        );
    }

    private static LocalDateTime toUtcDateTime(Instant instant) {
        return instant != null ? LocalDateTime.ofInstant(instant, ZoneOffset.UTC) : null;
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime dateTime = rs.getObject(column, LocalDateTime.class);
        return dateTime != null ? dateTime.toInstant(ZoneOffset.UTC) : null;
    }
}