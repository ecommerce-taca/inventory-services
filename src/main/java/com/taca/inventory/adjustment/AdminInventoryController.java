package com.taca.inventory.adjustment;

import com.taca.inventory.adjustment.dto.PagedResult;
import com.taca.inventory.adjustment.dto.ReconciliationItemResponse;
import com.taca.inventory.common.api.ApiResponse;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.observability.trace.TraceContext;
import com.taca.inventory.security.AuthorizationPolicy;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin/inventory")
public class AdminInventoryController {

    public static final String PERMISSION_RECONCILIATION_READ = "inventory.reconciliation.read";

    private final ReconciliationService reconciliationService;
    private final AuthorizationPolicy authorizationPolicy;

    public AdminInventoryController(
            ReconciliationService reconciliationService,
            AuthorizationPolicy authorizationPolicy
    ) {
        this.reconciliationService = Objects.requireNonNull(
                reconciliationService,
                "reconciliationService must not be null"
        );
        this.authorizationPolicy = Objects.requireNonNull(
                authorizationPolicy,
                "authorizationPolicy must not be null"
        );
    }

    @GetMapping("/reconciliation")
    public ApiResponse<List<ReconciliationItemResponse>> reconcile(
            @RequestParam(name = "sku_id", required = false) String rawSkuId,
            @RequestParam(name = "shop_id", required = false) String rawShopId,
            @RequestParam(name = "from", required = false) String rawFrom,
            @RequestParam(name = "to", required = false) String rawTo,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size
    ) {
        authorizationPolicy.requireAdminStepUp(PERMISSION_RECONCILIATION_READ);
        UUID skuId = parseOptionalUuid(rawSkuId, "sku_id");
        UUID shopId = parseOptionalUuid(rawShopId, "shop_id");
        Instant from = parseOptionalInstant(rawFrom, "from");
        Instant to = parseOptionalInstant(rawTo, "to");

        PagedResult<ReconciliationItemResponse> result =
                reconciliationService.reconcile(skuId, shopId, from, to, status, page, size);

        return ApiResponse.paginated(
                result.items(),
                currentRequestId(),
                result.page(),
                result.size(),
                result.total(),
                result.totalPages()
        );
    }

    private static UUID parseOptionalUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, field + " must be a valid UUID");
        }
    }

    private static Instant parseOptionalInstant(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, field + " must be a valid ISO-8601 instant");
        }
    }

    private static String currentRequestId() {
        TraceContext trace = TraceContext.current();
        return trace != null ? trace.requestId() : null;
    }
}