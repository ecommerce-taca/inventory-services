package com.taca.inventory.adjustment;

import com.taca.inventory.adjustment.dto.PagedResult;
import com.taca.inventory.adjustment.dto.ReconciliationItemResponse;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReconciliationService {

    public static final int DEFAULT_PAGE = 1;
    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 100;

    private final ReconciliationRepository reconciliationRepository;
    private final Clock clock;

    @Autowired
    public ReconciliationService(ReconciliationRepository reconciliationRepository) {
        this(reconciliationRepository, Clock.systemUTC());
    }

    public ReconciliationService(ReconciliationRepository reconciliationRepository, Clock clock) {
        this.reconciliationRepository = Objects.requireNonNull(
                reconciliationRepository,
                "reconciliationRepository must not be null"
        );
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(readOnly = true)
    public PagedResult<ReconciliationItemResponse> reconcile(
            UUID skuId,
            UUID shopId,
            Instant from,
            Instant to,
            String rawStatus,
            int page,
            int size
    ) {
        if (page < 1) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "page must be >= 1");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "size must be between 1 and " + MAX_SIZE);
        }
        if (from != null && to != null && from.isAfter(to)) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "from must not be after to");
        }

        String normalizedStatus = normalizeStatus(rawStatus);
        int offset = (page - 1) * size;
        long total = reconciliationRepository.countReconciliation(skuId, shopId, from, to, normalizedStatus);
        if (total == 0L || offset >= total) {
            return PagedResult.of(List.of(), page, size, total);
        }

        Instant asOf = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<ReconciliationItemResponse> items = reconciliationRepository.findReconciliationPage(
                skuId,
                shopId,
                from,
                to,
                normalizedStatus,
                size,
                offset,
                asOf
        );
        return PagedResult.of(items, page, size, total);
    }

    private static String normalizeStatus(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return null;
        }
        String normalized = rawStatus.trim().toUpperCase();
        if (!ReconciliationRepository.STATUS_MATCHED.equals(normalized)
                && !ReconciliationRepository.STATUS_MISMATCH.equals(normalized)) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "status must be MATCHED or MISMATCH"
            );
        }
        return normalized;
    }
}