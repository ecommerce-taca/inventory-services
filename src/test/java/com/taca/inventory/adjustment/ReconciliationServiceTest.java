package com.taca.inventory.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.taca.inventory.adjustment.dto.PagedResult;
import com.taca.inventory.adjustment.dto.ReconciliationItemResponse;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReconciliationServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T15:00:00Z");

    private ReconciliationRepository repository;
    private ReconciliationService service;

    @BeforeEach
    void setUp() {
        repository = mock(ReconciliationRepository.class);
        service = new ReconciliationService(repository, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void reconcile_rejectsInvalidPaginationStatusAndDateRange() {
        assertThatThrownBy(() -> service.reconcile(null, null, null, null, null, 0, 20))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        assertThatThrownBy(() -> service.reconcile(null, null, null, null, null, 1, 101))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        assertThatThrownBy(() -> service.reconcile(null, null, FIXED_NOW, FIXED_NOW.minusSeconds(10), null, 1, 20))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        assertThatThrownBy(() -> service.reconcile(null, null, null, null, "INVALID", 1, 20))
                .isInstanceOf(InventoryException.class)
                .extracting(e -> ((InventoryException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);

        verifyNoInteractions(repository);
    }

    @Test
    void reconcile_returnsEmptyPageWhenZeroMatches() {
        when(repository.countReconciliation(null, null, null, null, "MISMATCH")).thenReturn(0L);

        PagedResult<ReconciliationItemResponse> page = service.reconcile(null, null, null, null, "mismatch", 1, 20);

        assertThat(page.items()).isEmpty();
        assertThat(page.total()).isZero();
        assertThat(page.totalPages()).isZero();
    }
}