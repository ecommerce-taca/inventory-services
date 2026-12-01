package com.taca.inventory.idempotency;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class IdempotencyService {

    public static final Duration RETENTION = Duration.ofHours(24);
    public static final int MAX_KEY_LENGTH = 128;
    public static final String STATUS_COMPLETED = "COMPLETED";

    public record CachedResponse(int responseStatus, String responseSnapshot) {
    }

    private final IdempotencyRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public IdempotencyService(IdempotencyRepository repository, ObjectMapper objectMapper) {
        this(repository, objectMapper, Clock.systemUTC());
    }

    public IdempotencyService(IdempotencyRepository repository, ObjectMapper objectMapper, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public String validateKey(String key) {
        if (key == null) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "Idempotency-Key header is required"
            );
        }
        String trimmed = key.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_KEY_LENGTH) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "Idempotency-Key must be between 1 and " + MAX_KEY_LENGTH + " characters"
            );
        }
        return trimmed;
    }

    public String computeRequestHash(Object payload) {
        String json = objectMapper.writeValueAsString(payload);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    public Optional<CachedResponse> checkOrEvictExpired(
            String key,
            String operation,
            String callerScope,
            String requestHash,
            Instant now
    ) {
        Optional<IdempotencyRecord> existing = repository.findForUpdate(key, operation, callerScope);
        if (existing.isEmpty()) {
            return Optional.empty();
        }

        IdempotencyRecord record = existing.get();
        if (!record.expiresAt().isAfter(now)) {
            repository.deleteByKey(key, operation, callerScope);
            return Optional.empty();
        }

        if (!record.requestHash().equals(requestHash)) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_IDEMPOTENCY_CONFLICT,
                    "Idempotency key reused with a different request payload"
            );
        }

        if (STATUS_COMPLETED.equals(record.status())) {
            return Optional.of(new CachedResponse(record.responseStatus(), record.responseSnapshot()));
        }

        throw new InventoryException(
                ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                "Idempotent request is currently in progress"
        );
    }

    public void saveCompleted(
            String key,
            String operation,
            String callerScope,
            String requestHash,
            int responseStatus,
            String responseSnapshot,
            Instant now
    ) {
        IdempotencyRecord record = new IdempotencyRecord(
                key,
                operation,
                callerScope,
                requestHash,
                responseStatus,
                responseSnapshot,
                STATUS_COMPLETED,
                now,
                now.plus(RETENTION)
        );
        repository.insertCompleted(record);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<CachedResponse> resolveDuplicateKeyConflict(
            String key,
            String operation,
            String callerScope,
            String requestHash,
            Instant now
    ) {
        Optional<IdempotencyRecord> existing = repository.find(key, operation, callerScope);
        if (existing.isPresent()) {
            IdempotencyRecord record = existing.get();
            if (record.expiresAt().isAfter(now)) {
                if (!record.requestHash().equals(requestHash)) {
                    throw new InventoryException(
                            ErrorCode.INVENTORY_IDEMPOTENCY_CONFLICT,
                            "Idempotency key reused with a different request payload"
                    );
                }
                if (STATUS_COMPLETED.equals(record.status())) {
                    return Optional.of(new CachedResponse(record.responseStatus(), record.responseSnapshot()));
                }
            }
        }
        throw new InventoryException(
                ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                "Concurrent request detected for idempotency key"
        );
    }
}
