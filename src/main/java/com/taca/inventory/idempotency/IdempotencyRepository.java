package com.taca.inventory.idempotency;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class IdempotencyRepository {

    private static final RowMapper<IdempotencyRecord> ROW_MAPPER = (rs, rowNum) -> new IdempotencyRecord(
            rs.getString("idempotency_key"),
            rs.getString("operation"),
            rs.getString("caller_scope"),
            rs.getString("request_hash"),
            rs.getObject("response_status", Integer.class),
            rs.getString("response_snapshot"),
            rs.getString("status"),
            rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
            rs.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)
    );

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public IdempotencyRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<IdempotencyRecord> find(String key, String operation, String callerScope) {
        String sql = """
                SELECT idempotency_key, operation, caller_scope, request_hash,
                       response_status, response_snapshot, status, created_at, expires_at
                FROM idempotency_keys
                WHERE idempotency_key = :key
                  AND operation = :operation
                  AND caller_scope = :callerScope
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("key", key)
                .addValue("operation", operation)
                .addValue("callerScope", callerScope);
        return jdbcTemplate.query(sql, params, ROW_MAPPER).stream().findFirst();
    }

    public Optional<IdempotencyRecord> findForUpdate(String key, String operation, String callerScope) {
        String sql = """
                SELECT idempotency_key, operation, caller_scope, request_hash,
                       response_status, response_snapshot, status, created_at, expires_at
                FROM idempotency_keys
                WHERE idempotency_key = :key
                  AND operation = :operation
                  AND caller_scope = :callerScope
                FOR UPDATE
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("key", key)
                .addValue("operation", operation)
                .addValue("callerScope", callerScope);
        return jdbcTemplate.query(sql, params, ROW_MAPPER).stream().findFirst();
    }

    public void insertCompleted(IdempotencyRecord record) {
        String sql = """
                INSERT INTO idempotency_keys (
                    idempotency_key, operation, caller_scope, request_hash,
                    response_status, response_snapshot, status, created_at, expires_at
                ) VALUES (
                    :idempotencyKey, :operation, :callerScope, :requestHash,
                    :responseStatus, CAST(:responseSnapshot AS JSON), :status, :createdAt, :expiresAt
                )
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("idempotencyKey", record.idempotencyKey())
                .addValue("operation", record.operation())
                .addValue("callerScope", record.callerScope())
                .addValue("requestHash", record.requestHash())
                .addValue("responseStatus", record.responseStatus())
                .addValue("responseSnapshot", record.responseSnapshot())
                .addValue("status", record.status())
                .addValue("createdAt", LocalDateTime.ofInstant(record.createdAt(), ZoneOffset.UTC))
                .addValue("expiresAt", LocalDateTime.ofInstant(record.expiresAt(), ZoneOffset.UTC));
        jdbcTemplate.update(sql, params);
    }

    public int deleteByKey(String key, String operation, String callerScope) {
        String sql = """
                DELETE FROM idempotency_keys
                WHERE idempotency_key = :key
                  AND operation = :operation
                  AND caller_scope = :callerScope
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("key", key)
                .addValue("operation", operation)
                .addValue("callerScope", callerScope);
        return jdbcTemplate.update(sql, params);
    }

    public int deleteExpired(Instant now, int limit) {
        String sql = """
                DELETE FROM idempotency_keys
                WHERE expires_at <= :now
                LIMIT :limit
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("now", LocalDateTime.ofInstant(now, ZoneOffset.UTC))
                .addValue("limit", limit);
        return jdbcTemplate.update(sql, params);
    }
}
