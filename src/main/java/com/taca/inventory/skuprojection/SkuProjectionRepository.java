package com.taca.inventory.skuprojection;

import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.uuid.UuidBinaryCodec;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SkuProjectionRepository {

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public SkuProjectionRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public int updateIfNewerVersion(
            UUID skuId,
            String sellerSku,
            InventoryItemStatus status,
            long sourceVersion,
            Instant updatedAt
    ) {
        String sql = """
                UPDATE inventory_items
                SET seller_sku = COALESCE(:sellerSku, seller_sku),
                    status = COALESCE(:status, status),
                    source_version = :sourceVersion,
                    updated_at = :updatedAt
                WHERE sku_id = :skuId
                  AND source_version < :sourceVersion
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("skuId", UuidBinaryCodec.toBytes(skuId), Types.BINARY)
                .addValue("sellerSku", sellerSku, Types.VARCHAR)
                .addValue("status", status != null ? status.name() : null, Types.VARCHAR)
                .addValue("sourceVersion", sourceVersion, Types.BIGINT)
                .addValue("updatedAt", LocalDateTime.ofInstant(updatedAt, ZoneOffset.UTC));
        return jdbcTemplate.update(sql, params);
    }
}