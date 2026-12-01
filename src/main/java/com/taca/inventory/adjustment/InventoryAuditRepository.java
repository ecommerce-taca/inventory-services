package com.taca.inventory.adjustment;

import com.taca.inventory.common.uuid.UuidBinaryCodec;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class InventoryAuditRepository {

    private static final String INSERT_SQL = """
            INSERT INTO inventory_audits (
                id,
                actor_user_id,
                actor_role,
                shop_id,
                sku_id,
                operation,
                reason,
                before_summary,
                after_summary,
                trace_id,
                request_id,
                occurred_at
            ) VALUES (
                :id,
                :actorUserId,
                :actorRole,
                :shopId,
                :skuId,
                :operation,
                :reason,
                CAST(:beforeSummary AS JSON),
                CAST(:afterSummary AS JSON),
                :traceId,
                :requestId,
                :occurredAt
            )
            """;

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public InventoryAuditRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public int insert(InventoryAuditRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(record.id()), Types.BINARY)
                .addValue(
                        "actorUserId",
                        record.actorUserId() != null ? UuidBinaryCodec.toBytes(record.actorUserId()) : null,
                        Types.BINARY
                )
                .addValue("actorRole", record.actorRole(), Types.VARCHAR)
                .addValue("shopId", UuidBinaryCodec.toBytes(record.shopId()), Types.BINARY)
                .addValue("skuId", UuidBinaryCodec.toBytes(record.skuId()), Types.BINARY)
                .addValue("operation", record.operation(), Types.VARCHAR)
                .addValue("reason", record.reason(), Types.VARCHAR)
                .addValue("beforeSummary", record.beforeSummaryJson(), Types.VARCHAR)
                .addValue("afterSummary", record.afterSummaryJson(), Types.VARCHAR)
                .addValue("traceId", record.traceId(), Types.VARCHAR)
                .addValue("requestId", record.requestId(), Types.VARCHAR)
                .addValue("occurredAt", toUtcDateTime(record.occurredAt()));
        return jdbcTemplate.update(INSERT_SQL, params);
    }

    private static LocalDateTime toUtcDateTime(Instant instant) {
        return instant != null ? LocalDateTime.ofInstant(instant, ZoneOffset.UTC) : null;
    }
}