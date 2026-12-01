package com.taca.inventory.adjustment;

import com.taca.inventory.adjustment.dto.ReconciliationItemResponse;
import com.taca.inventory.common.uuid.UuidBinaryCodec;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReconciliationRepository {

    public static final String STATUS_MATCHED = "MATCHED";
    public static final String STATUS_MISMATCH = "MISMATCH";

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public ReconciliationRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public List<ReconciliationItemResponse> findReconciliationPage(
            UUID skuId,
            UUID shopId,
            Instant from,
            Instant to,
            String status,
            int limit,
            int offset,
            Instant asOf
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("limit", limit, Types.INTEGER)
                .addValue("offset", offset, Types.INTEGER);
        String baseQuery = buildBaseQuery(skuId, shopId, from, to, status, params);
        String sql = "SELECT * FROM (" + baseQuery + ") recon ORDER BY recon.sku_id ASC LIMIT :limit OFFSET :offset";
        return jdbcTemplate.query(sql, params, (rs, rowNum) -> mapRow(rs, asOf));
    }

    public long countReconciliation(
            UUID skuId,
            UUID shopId,
            Instant from,
            Instant to,
            String status
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String baseQuery = buildBaseQuery(skuId, shopId, from, to, status, params);
        String sql = "SELECT COUNT(*) FROM (" + baseQuery + ") recon";
        Long count = jdbcTemplate.queryForObject(sql, params, Long.class);
        return count != null ? count : 0L;
    }

    private String buildBaseQuery(
            UUID skuId,
            UUID shopId,
            Instant from,
            Instant to,
            String status,
            MapSqlParameterSource params
    ) {
        StringBuilder movementFilter = new StringBuilder();
        if (from != null) {
            movementFilter.append(" AND occurred_at >= :fromTs");
            params.addValue("fromTs", toUtcDateTime(from));
        }
        if (to != null) {
            movementFilter.append(" AND occurred_at <= :toTs");
            params.addValue("toTs", toUtcDateTime(to));
        }

        StringBuilder itemFilter = new StringBuilder();
        if (skuId != null) {
            itemFilter.append(" AND b.sku_id = :skuId");
            params.addValue("skuId", UuidBinaryCodec.toBytes(skuId), Types.BINARY);
        }
        if (shopId != null) {
            itemFilter.append(" AND b.shop_id = :shopId");
            params.addValue("shopId", UuidBinaryCodec.toBytes(shopId), Types.BINARY);
        }

        StringBuilder inner = new StringBuilder("""
                SELECT
                    b.sku_id,
                    b.shop_id,
                    b.qty_available AS balance_available_qty,
                    b.qty_reserved AS balance_reserved_qty,
                    COALESCE(m.sum_delta_available, 0) AS movement_delta_available,
                    COALESCE(m.sum_delta_reserved, 0) AS movement_delta_reserved,
                    COALESCE(r.active_reservations, 0) AS active_reservations,
                    (b.qty_available - COALESCE(m.sum_delta_available, 0)) AS difference,
                    CASE
                        WHEN b.qty_available = COALESCE(m.sum_delta_available, 0) THEN 'MATCHED'
                        ELSE 'MISMATCH'
                    END AS reconciliation_status
                FROM inventory_items b
                LEFT JOIN (
                    SELECT sku_id,
                           SUM(delta_available) AS sum_delta_available,
                           SUM(delta_reserved) AS sum_delta_reserved
                    FROM stock_movements
                    WHERE 1 = 1
                """)
                .append(movementFilter)
                .append("""
                    GROUP BY sku_id
                ) m ON m.sku_id = b.sku_id
                LEFT JOIN (
                    SELECT sri.sku_id,
                           COUNT(DISTINCT sr.id) AS active_reservations
                    FROM stock_reservation_items sri
                    JOIN stock_reservations sr ON sr.id = sri.reservation_id
                    WHERE sr.status = 'RESERVED'
                    GROUP BY sri.sku_id
                ) r ON r.sku_id = b.sku_id
                WHERE 1 = 1
                """)
                .append(itemFilter);

        if (status != null) {
            params.addValue("status", status, Types.VARCHAR);
            return "SELECT * FROM (" + inner + ") filtered WHERE filtered.reconciliation_status = :status";
        }
        return inner.toString();
    }

    private static ReconciliationItemResponse mapRow(ResultSet rs, Instant asOf) throws SQLException {
        return new ReconciliationItemResponse(
                UuidBinaryCodec.fromBytes(rs.getBytes("sku_id")),
                UuidBinaryCodec.fromBytes(rs.getBytes("shop_id")),
                new ReconciliationItemResponse.BalanceSummary(
                        rs.getLong("balance_available_qty"),
                        rs.getLong("balance_reserved_qty")
                ),
                new ReconciliationItemResponse.MovementSum(
                        rs.getLong("movement_delta_available"),
                        rs.getLong("movement_delta_reserved")
                ),
                rs.getLong("active_reservations"),
                rs.getLong("difference"),
                rs.getString("reconciliation_status"),
                asOf
        );
    }

    private static LocalDateTime toUtcDateTime(Instant instant) {
        return instant != null ? LocalDateTime.ofInstant(instant, ZoneOffset.UTC) : null;
    }
}