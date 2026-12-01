package com.taca.inventory.balance;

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
public class BalanceRepository {

    private static final String SELECT_COLUMNS = """
            SELECT id,
                   sku_id,
                   product_id,
                   shop_id,
                   seller_sku,
                   status,
                   qty_available,
                   qty_reserved,
                   version,
                   source_version,
                   created_at,
                   updated_at
            FROM inventory_items
            """;

    private static final String FIND_BY_SKU_ID_SQL = SELECT_COLUMNS + """
            WHERE sku_id = :skuId
            """;

    private static final String FIND_ALL_BY_SKU_IDS_SQL = SELECT_COLUMNS + """
            WHERE sku_id IN (:skuIds)
            ORDER BY sku_id ASC
            """;

    private static final String COMPARE_AND_SET_BALANCE_SQL = """
            UPDATE inventory_items
            SET qty_available = :newAvailable,
                qty_reserved = :newReserved,
                version = version + 1,
                updated_at = UTC_TIMESTAMP(6)
            WHERE sku_id = :skuId
              AND version = :expectedVersion
            """;

    private static final String INSERT_IF_ABSENT_SQL = """
            INSERT IGNORE INTO inventory_items (
                id,
                sku_id,
                product_id,
                shop_id,
                seller_sku,
                status,
                qty_available,
                qty_reserved,
                version,
                source_version,
                created_at,
                updated_at
            ) VALUES (
                :id,
                :skuId,
                :productId,
                :shopId,
                :sellerSku,
                :status,
                :qtyAvailable,
                :qtyReserved,
                :version,
                :sourceVersion,
                :createdAt,
                :updatedAt
            )
            """;

    private static final RowMapper<InventoryBalance> ROW_MAPPER = BalanceRepository::mapRow;

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public BalanceRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public Optional<InventoryBalance> findBySkuId(UUID skuId) {
        if (skuId == null) {
            return Optional.empty();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("skuId", UuidBinaryCodec.toBytes(skuId), Types.BINARY);
        return jdbcTemplate.query(FIND_BY_SKU_ID_SQL, params, ROW_MAPPER)
                .stream()
                .findFirst();
    }

    public List<InventoryBalance> findAllBySkuIds(List<UUID> skuIds) {
        if (skuIds == null || skuIds.isEmpty()) {
            return List.of();
        }
        List<byte[]> encodedSkuIds = skuIds.stream()
                .map(UuidBinaryCodec::toBytes)
                .toList();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("skuIds", encodedSkuIds);
        return jdbcTemplate.query(FIND_ALL_BY_SKU_IDS_SQL, params, ROW_MAPPER);
    }

    public int compareAndSetBalance(
            UUID skuId,
            long expectedVersion,
            long newAvailable,
            long newReserved
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("skuId", UuidBinaryCodec.toBytes(skuId), Types.BINARY)
                .addValue("expectedVersion", expectedVersion, Types.BIGINT)
                .addValue("newAvailable", newAvailable, Types.BIGINT)
                .addValue("newReserved", newReserved, Types.BIGINT);
        return jdbcTemplate.update(COMPARE_AND_SET_BALANCE_SQL, params);
    }

    public int insertIfAbsent(InventoryBalance item) {
        Objects.requireNonNull(item, "item must not be null");
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", UuidBinaryCodec.toBytes(item.id()), Types.BINARY)
                .addValue("skuId", UuidBinaryCodec.toBytes(item.skuId()), Types.BINARY)
                .addValue("productId", UuidBinaryCodec.toBytes(item.productId()), Types.BINARY)
                .addValue("shopId", UuidBinaryCodec.toBytes(item.shopId()), Types.BINARY)
                .addValue("sellerSku", item.sellerSku(), Types.VARCHAR)
                .addValue("status", item.status().name(), Types.VARCHAR)
                .addValue("qtyAvailable", item.qtyAvailable(), Types.BIGINT)
                .addValue("qtyReserved", item.qtyReserved(), Types.BIGINT)
                .addValue("version", item.version(), Types.BIGINT)
                .addValue("sourceVersion", item.sourceVersion(), Types.BIGINT)
                .addValue("createdAt", toUtcDateTime(item.createdAt()))
                .addValue("updatedAt", toUtcDateTime(item.updatedAt()));
        return jdbcTemplate.update(INSERT_IF_ABSENT_SQL, params);
    }

    public List<InventoryBalance> findPageByShop(
            UUID shopId,
            UUID skuId,
            UUID productId,
            InventoryItemStatus status,
            int limit,
            int offset
    ) {
        StringBuilder sql = new StringBuilder(SELECT_COLUMNS).append(" WHERE shop_id = :shopId");
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("shopId", UuidBinaryCodec.toBytes(shopId), Types.BINARY)
                .addValue("limit", limit, Types.INTEGER)
                .addValue("offset", offset, Types.INTEGER);
        if (skuId != null) {
            sql.append(" AND sku_id = :skuId");
            params.addValue("skuId", UuidBinaryCodec.toBytes(skuId), Types.BINARY);
        }
        if (productId != null) {
            sql.append(" AND product_id = :productId");
            params.addValue("productId", UuidBinaryCodec.toBytes(productId), Types.BINARY);
        }
        if (status != null) {
            sql.append(" AND status = :status");
            params.addValue("status", status.name(), Types.VARCHAR);
        }
        sql.append(" ORDER BY updated_at DESC, sku_id ASC LIMIT :limit OFFSET :offset");
        return jdbcTemplate.query(sql.toString(), params, ROW_MAPPER);
    }

    public long countByShop(
            UUID shopId,
            UUID skuId,
            UUID productId,
            InventoryItemStatus status
    ) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM inventory_items WHERE shop_id = :shopId");
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("shopId", UuidBinaryCodec.toBytes(shopId), Types.BINARY);
        if (skuId != null) {
            sql.append(" AND sku_id = :skuId");
            params.addValue("skuId", UuidBinaryCodec.toBytes(skuId), Types.BINARY);
        }
        if (productId != null) {
            sql.append(" AND product_id = :productId");
            params.addValue("productId", UuidBinaryCodec.toBytes(productId), Types.BINARY);
        }
        if (status != null) {
            sql.append(" AND status = :status");
            params.addValue("status", status.name(), Types.VARCHAR);
        }
        Long count = jdbcTemplate.queryForObject(sql.toString(), params, Long.class);
        return count != null ? count : 0L;
    }

    private static InventoryBalance mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new InventoryBalance(
                UuidBinaryCodec.fromBytes(rs.getBytes("id")),
                UuidBinaryCodec.fromBytes(rs.getBytes("sku_id")),
                UuidBinaryCodec.fromBytes(rs.getBytes("product_id")),
                UuidBinaryCodec.fromBytes(rs.getBytes("shop_id")),
                rs.getString("seller_sku"),
                InventoryItemStatus.valueOf(rs.getString("status")),
                rs.getLong("qty_available"),
                rs.getLong("qty_reserved"),
                rs.getLong("version"),
                rs.getLong("source_version"),
                readUtcInstant(rs, "created_at"),
                readUtcInstant(rs, "updated_at")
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