package com.taca.inventory.movement;

import com.taca.inventory.common.uuid.UuidBinaryCodec;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MovementRepository {

    private static final String INSERT_SQL = """
            INSERT INTO stock_movements (
                id,
                sku_id,
                reservation_id,
                order_intent_id,
                delta_available,
                delta_reserved,
                reason,
                source,
                actor_user_id,
                reference_id,
                occurred_at
            ) VALUES (
                :id,
                :skuId,
                :reservationId,
                :orderIntentId,
                :deltaAvailable,
                :deltaReserved,
                :reason,
                :source,
                :actorUserId,
                :referenceId,
                :occurredAt
            )
            """;

    private static final String FIND_BY_SKU_ID_SQL = """
            SELECT
                id,
                sku_id,
                reservation_id,
                order_intent_id,
                delta_available,
                delta_reserved,
                reason,
                source,
                actor_user_id,
                reference_id,
                occurred_at
            FROM stock_movements
            WHERE sku_id = :skuId
            ORDER BY occurred_at ASC, id ASC
            """;

    private static final String SUM_DELTAS_BY_SKU_ID_SQL = """
            SELECT
                COALESCE(SUM(delta_available), 0) AS sum_delta_available,
                COALESCE(SUM(delta_reserved), 0) AS sum_delta_reserved
            FROM stock_movements
            WHERE sku_id = :skuId
            """;

    private static final RowMapper<StockMovement> STOCK_MOVEMENT_ROW_MAPPER = MovementRepository::mapStockMovement;

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public MovementRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public StockMovement append(StockMovement movement) {
        Objects.requireNonNull(movement, "movement must not be null");

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(movement.id()), Types.BINARY)
                .addValue("skuId", UuidBinaryCodec.toBytes(movement.skuId()), Types.BINARY)
                .addValue("reservationId", toNullableBytes(movement.reservationId()), Types.BINARY)
                .addValue("orderIntentId", toNullableBytes(movement.orderIntentId()), Types.BINARY)
                .addValue("deltaAvailable", movement.deltaAvailable(), Types.BIGINT)
                .addValue("deltaReserved", movement.deltaReserved(), Types.BIGINT)
                .addValue("reason", movement.reason().name(), Types.VARCHAR)
                .addValue("source", movement.source().name(), Types.VARCHAR)
                .addValue("actorUserId", toNullableBytes(movement.actorUserId()), Types.BINARY)
                .addValue("referenceId", movement.referenceId(), Types.VARCHAR)
                .addValue("occurredAt", LocalDateTime.ofInstant(movement.occurredAt(), ZoneOffset.UTC));

        jdbcTemplate.update(INSERT_SQL, params);
        return movement;
    }

    public List<StockMovement> findBySkuId(UUID skuId) {
        Objects.requireNonNull(skuId, "skuId must not be null");

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("skuId", UuidBinaryCodec.toBytes(skuId), Types.BINARY);

        return jdbcTemplate.query(FIND_BY_SKU_ID_SQL, params, STOCK_MOVEMENT_ROW_MAPPER);
    }

    public MovementTotals sumDeltasBySkuId(UUID skuId) {
        Objects.requireNonNull(skuId, "skuId must not be null");

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("skuId", UuidBinaryCodec.toBytes(skuId), Types.BINARY);

        MovementTotals totals = jdbcTemplate.queryForObject(
                SUM_DELTAS_BY_SKU_ID_SQL,
                params,
                (rs, rowNum) -> new MovementTotals(
                        rs.getLong("sum_delta_available"),
                        rs.getLong("sum_delta_reserved")
                )
        );
        return totals != null ? totals : new MovementTotals(0L, 0L);
    }

    private static StockMovement mapStockMovement(ResultSet rs, int rowNum) throws SQLException {
        LocalDateTime occurredAtUtc = rs.getObject("occurred_at", LocalDateTime.class);
        return new StockMovement(
                UuidBinaryCodec.fromBytes(rs.getBytes("id")),
                UuidBinaryCodec.fromBytes(rs.getBytes("sku_id")),
                fromNullableBytes(rs.getBytes("reservation_id")),
                fromNullableBytes(rs.getBytes("order_intent_id")),
                rs.getLong("delta_available"),
                rs.getLong("delta_reserved"),
                MovementReason.valueOf(rs.getString("reason")),
                StockAdjustmentSource.valueOf(rs.getString("source")),
                fromNullableBytes(rs.getBytes("actor_user_id")),
                rs.getString("reference_id"),
                occurredAtUtc.toInstant(ZoneOffset.UTC)
        );
    }

    private static byte[] toNullableBytes(UUID uuid) {
        return uuid != null ? UuidBinaryCodec.toBytes(uuid) : null;
    }

    private static UUID fromNullableBytes(byte[] bytes) {
        return bytes != null ? UuidBinaryCodec.fromBytes(bytes) : null;
    }
}
