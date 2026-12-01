package com.taca.inventory.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
class IdempotencyServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final String OPERATION = "RESERVATION_CREATE";
    private static final String CALLER_SCOPE = "internal:service";

    @Mock
    private IdempotencyRepository repository;

    private IdempotencyService service;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = JsonMapper.builder().build();
        service = new IdempotencyService(repository, objectMapper, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void validateKey_returnsTrimmedKeyWhenValid() {
        assertThat(service.validateKey("  req-123  ")).isEqualTo("req-123");
        assertThat(service.validateKey("a".repeat(IdempotencyService.MAX_KEY_LENGTH)))
                .hasSize(IdempotencyService.MAX_KEY_LENGTH);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", " \t "})
    void validateKey_throwsInvalidInputWhenNullOrBlank(String invalidKey) {
        InventoryException ex = catchThrowableOfType(InventoryException.class, () -> service.validateKey(invalidKey));
        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);
    }

    @Test
    void validateKey_throwsInvalidInputWhenExceedsMaxLength() {
        String tooLong = "x".repeat(IdempotencyService.MAX_KEY_LENGTH + 1);
        InventoryException ex = catchThrowableOfType(InventoryException.class, () -> service.validateKey(tooLong));
        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);
    }

    @Test
    void computeRequestHash_returnsDeterministicLowercaseSha256Hex() {
        record SamplePayload(UUID id, List<String> items) {}
        UUID id = UUID.fromString("11111111-1111-1111-1111-111111111111");

        String hashA = service.computeRequestHash(new SamplePayload(id, List.of("sku-1", "sku-2")));
        String hashB = service.computeRequestHash(new SamplePayload(id, List.of("sku-1", "sku-2")));
        String hashDiff = service.computeRequestHash(new SamplePayload(id, List.of("sku-1", "sku-3")));

        assertThat(hashA).matches("^[0-9a-f]{64}$");
        assertThat(hashA).isEqualTo(hashB);
        assertThat(hashA).isNotEqualTo(hashDiff);
    }

    @Test
    void checkOrEvictExpired_deletesExpiredAndReturnsEmpty() {
        var expired = new IdempotencyRecord(
                "key-1", OPERATION, CALLER_SCOPE, "hash-1", 201, "{}", "COMPLETED",
                NOW.minus(Duration.ofHours(24)), NOW
        );
        when(repository.findForUpdate("key-1", OPERATION, CALLER_SCOPE)).thenReturn(Optional.of(expired));

        var result = service.checkOrEvictExpired("key-1", OPERATION, CALLER_SCOPE, "hash-1", NOW);

        assertThat(result).isEmpty();
        verify(repository).deleteByKey("key-1", OPERATION, CALLER_SCOPE);
    }

    @Test
    void checkOrEvictExpired_throwsConflictWhenHashMismatches() {
        var active = new IdempotencyRecord(
                "key-1", OPERATION, CALLER_SCOPE, "original-hash", 201, "{}", "COMPLETED",
                NOW.minus(Duration.ofMinutes(5)), NOW.plus(Duration.ofHours(23))
        );
        when(repository.findForUpdate("key-1", OPERATION, CALLER_SCOPE)).thenReturn(Optional.of(active));

        InventoryException ex = catchThrowableOfType(
                InventoryException.class,
                () -> service.checkOrEvictExpired("key-1", OPERATION, CALLER_SCOPE, "different-hash", NOW)
        );
        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVENTORY_IDEMPOTENCY_CONFLICT);
        verify(repository, never()).deleteByKey(anyString(), anyString(), anyString());
    }

    @Test
    void checkOrEvictExpired_returnsCachedResponseWhenCompletedAndHashMatches() {
        String snapshot = """
                {"reservation_id":"abc"}""".trim();
        var active = new IdempotencyRecord(
                "key-1", OPERATION, CALLER_SCOPE, "hash-1", 201, snapshot, "COMPLETED",
                NOW.minus(Duration.ofMinutes(5)), NOW.plus(Duration.ofHours(23))
        );
        when(repository.findForUpdate("key-1", OPERATION, CALLER_SCOPE)).thenReturn(Optional.of(active));

        var result = service.checkOrEvictExpired("key-1", OPERATION, CALLER_SCOPE, "hash-1", NOW);

        assertThat(result).isPresent();
        assertThat(result.get().responseStatus()).isEqualTo(201);
        assertThat(result.get().responseSnapshot()).isEqualTo(snapshot);
    }

    @Test
    void saveCompleted_persistsRecordWith24HourRetention() {
        String snapshot = """
                {"status":"RESERVED"}""".trim();
        service.saveCompleted("key-1", OPERATION, CALLER_SCOPE, "hash-1", 201, snapshot, NOW);

        ArgumentCaptor<IdempotencyRecord> captor = ArgumentCaptor.forClass(IdempotencyRecord.class);
        verify(repository).insertCompleted(captor.capture());

        IdempotencyRecord saved = captor.getValue();
        assertThat(saved.idempotencyKey()).isEqualTo("key-1");
        assertThat(saved.status()).isEqualTo("COMPLETED");
        assertThat(saved.expiresAt()).isEqualTo(NOW.plus(Duration.ofHours(24)));
    }
}
