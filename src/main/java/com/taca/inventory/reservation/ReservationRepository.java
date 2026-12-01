package com.taca.inventory.reservation;

import com.taca.inventory.common.uuid.UuidBinaryCodec;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationRepository {

    private static final String SELECT_COLUMNS = """
            SELECT id, order_intent_id, order_id, idempotency_key, status,
                   expires_at, committed_at, released_at, release_reason,
                   expired_at, created_at, updated_at
            FROM stock_reservations
            """;

    private static final RowMapper<StockReservation> RESERVATION_ROW_MAPPER = ReservationRepository::mapReservation;
    private static final RowMapper<StockReservationItem> ITEM_ROW_MAPPER = ReservationRepository::mapItem;

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public ReservationRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public void insertReservation(StockReservation reservation) {
        String sql = """
                INSERT INTO stock_reservations (
                    id, order_intent_id, order_id, idempotency_key, status,
                    expires_at, committed_at, released_at, release_reason,
                    expired_at, created_at, updated_at
                ) VALUES (
                    :id, :orderIntentId, :orderId, :idempotencyKey, :status,
                    :expiresAt, :committedAt, :releasedAt, :releaseReason,
                    :expiredAt, :createdAt, :updatedAt
                )
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(reservation.id()), Types.BINARY)
                .addValue("orderIntentId", UuidBinaryCodec.toBytes(reservation.orderIntentId()), Types.BINARY)
                .addValue("orderId", toNullableBytes(reservation.orderId()), Types.BINARY)
                .addValue("idempotencyKey", reservation.idempotencyKey(), Types.VARCHAR)
                .addValue("status", reservation.status().name(), Types.VARCHAR)
                .addValue("expiresAt", toUtcDateTime(reservation.expiresAt()))
                .addValue("committedAt", toUtcDateTime(reservation.committedAt()))
                .addValue("releasedAt", toUtcDateTime(reservation.releasedAt()))
                .addValue("releaseReason", reservation.releaseReason(), Types.VARCHAR)
                .addValue("expiredAt", toUtcDateTime(reservation.expiredAt()))
                .addValue("createdAt", toUtcDateTime(reservation.createdAt()))
                .addValue("updatedAt", toUtcDateTime(reservation.updatedAt()));
        jdbcTemplate.update(sql, params);
    }

    public void insertItems(List<StockReservationItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        String sql = """
                INSERT INTO stock_reservation_items (
                    id, reservation_id, sku_id, quantity, created_at
                ) VALUES (
                    :id, :reservationId, :skuId, :quantity, :createdAt
                )
                """;
        MapSqlParameterSource[] batchParams = items.stream()
                .map(item -> new MapSqlParameterSource()
                        .addValue("id", UuidBinaryCodec.toBytes(item.id()), Types.BINARY)
                        .addValue("reservationId", UuidBinaryCodec.toBytes(item.reservationId()), Types.BINARY)
                        .addValue("skuId", UuidBinaryCodec.toBytes(item.skuId()), Types.BINARY)
                        .addValue("quantity", item.quantity(), Types.BIGINT)
                        .addValue("createdAt", toUtcDateTime(item.createdAt())))
                .toArray(MapSqlParameterSource[]::new);
        jdbcTemplate.batchUpdate(sql, batchParams);
    }

    public Optional<StockReservation> findById(UUID id) {
        String sql = SELECT_COLUMNS + " WHERE id = :id";
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(id), Types.BINARY);
        return jdbcTemplate.query(sql, params, RESERVATION_ROW_MAPPER).stream().findFirst();
    }

    public Optional<StockReservation> findByOrderId(UUID orderId) {
        String sql = SELECT_COLUMNS + " WHERE order_id = :orderId ORDER BY created_at DESC LIMIT 1";
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("orderId", UuidBinaryCodec.toBytes(orderId), Types.BINARY);
        return jdbcTemplate.query(sql, params, RESERVATION_ROW_MAPPER).stream().findFirst();
    }

    public Optional<StockReservation> findByIdForUpdate(UUID id) {
        String sql = SELECT_COLUMNS + " WHERE id = :id FOR UPDATE";
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(id), Types.BINARY);
        return jdbcTemplate.query(sql, params, RESERVATION_ROW_MAPPER).stream().findFirst();
    }

    public List<StockReservationItem> findItemsByReservationId(UUID reservationId) {
        String sql = """
                SELECT id, reservation_id, sku_id, quantity, created_at
                FROM stock_reservation_items
                WHERE reservation_id = :reservationId
                ORDER BY sku_id ASC
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("reservationId", UuidBinaryCodec.toBytes(reservationId), Types.BINARY);
        return jdbcTemplate.query(sql, params, ITEM_ROW_MAPPER);
    }

    public int updateStatusToCommitted(UUID id, UUID orderId, Instant committedAt, Instant updatedAt) {
        String sql = """
                UPDATE stock_reservations
                SET status = 'COMMITTED',
                    order_id = :orderId,
                    committed_at = :committedAt,
                    updated_at = :updatedAt
                WHERE id = :id
                  AND status = 'RESERVED'
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(id), Types.BINARY)
                .addValue("orderId", UuidBinaryCodec.toBytes(orderId), Types.BINARY)
                .addValue("committedAt", toUtcDateTime(committedAt))
                .addValue("updatedAt", toUtcDateTime(updatedAt));
        return jdbcTemplate.update(sql, params);
    }

    public int updateStatusToReleased(UUID id, String releaseReason, Instant releasedAt, Instant updatedAt) {
        String sql = """
                UPDATE stock_reservations
                SET status = 'RELEASED',
                    release_reason = :releaseReason,
                    released_at = :releasedAt,
                    updated_at = :updatedAt
                WHERE id = :id
                  AND status IN ('RESERVED', 'COMMITTED')
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(id), Types.BINARY)
                .addValue("releaseReason", releaseReason, Types.VARCHAR)
                .addValue("releasedAt", toUtcDateTime(releasedAt))
                .addValue("updatedAt", toUtcDateTime(updatedAt));
        return jdbcTemplate.update(sql, params);
    }

    public List<UUID> findExpiredReservationIds(Instant now, int batchSize) {
        String sql = """
                SELECT id
                FROM stock_reservations
                WHERE status = 'RESERVED'
                  AND expires_at <= :now
                ORDER BY expires_at ASC, id ASC
                LIMIT :batchSize
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("now", toUtcDateTime(now))
                .addValue("batchSize", batchSize, Types.INTEGER);
        return jdbcTemplate.query(sql, params, (rs, rowNum) -> UuidBinaryCodec.fromBytes(rs.getBytes("id")));
    }

    public int updateStatusToExpired(UUID id, Instant expiredAt, Instant updatedAt) {
        String sql = """
                UPDATE stock_reservations
                SET status = 'EXPIRED',
                    expired_at = :expiredAt,
                    updated_at = :updatedAt
                WHERE id = :id
                  AND status = 'RESERVED'
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(id), Types.BINARY)
                .addValue("expiredAt", toUtcDateTime(expiredAt))
                .addValue("updatedAt", toUtcDateTime(updatedAt));
        return jdbcTemplate.update(sql, params);
    }

    private static StockReservation mapReservation(ResultSet rs, int rowNum) throws SQLException {
        return new StockReservation(
                UuidBinaryCodec.fromBytes(rs.getBytes("id")),
                UuidBinaryCodec.fromBytes(rs.getBytes("order_intent_id")),
                fromNullableBytes(rs.getBytes("order_id")),
                rs.getString("idempotency_key"),
                ReservationStatus.valueOf(rs.getString("status")),
                readUtcInstant(rs, "expires_at"),
                readUtcInstant(rs, "committed_at"),
                readUtcInstant(rs, "released_at"),
                rs.getString("release_reason"),
                readUtcInstant(rs, "expired_at"),
                readUtcInstant(rs, "created_at"),
                readUtcInstant(rs, "updated_at")
        );
    }

    private static StockReservationItem mapItem(ResultSet rs, int rowNum) throws SQLException {
        return new StockReservationItem(
                UuidBinaryCodec.fromBytes(rs.getBytes("id")),
                UuidBinaryCodec.fromBytes(rs.getBytes("reservation_id")),
                UuidBinaryCodec.fromBytes(rs.getBytes("sku_id")),
                rs.getLong("quantity"),
                readUtcInstant(rs, "created_at")
        );
    }

    private static byte[] toNullableBytes(UUID uuid) {
        return uuid != null ? UuidBinaryCodec.toBytes(uuid) : null;
    }

    private static UUID fromNullableBytes(byte[] bytes) {
        return bytes != null ? UuidBinaryCodec.fromBytes(bytes) : null;
    }

    private static LocalDateTime toUtcDateTime(Instant instant) {
        return instant != null ? LocalDateTime.ofInstant(instant, ZoneOffset.UTC) : null;
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime dateTime = rs.getObject(column, LocalDateTime.class);
        return dateTime != null ? dateTime.toInstant(ZoneOffset.UTC) : null;
    }
}