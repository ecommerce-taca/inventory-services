package com.taca.inventory.adjustment;

import com.taca.inventory.adjustment.dto.AdjustInventoryRequest;
import com.taca.inventory.adjustment.dto.AdjustInventoryResponse;
import com.taca.inventory.adjustment.dto.PagedResult;
import com.taca.inventory.adjustment.dto.SellerInventoryItemResponse;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.api.ApiResponse;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.observability.trace.TraceContext;
import com.taca.inventory.security.ActorContext;
import com.taca.inventory.security.AuthorizationPolicy;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/seller/inventory")
public class SellerInventoryController {

    private final SellerInventoryQueryService queryService;
    private final AdjustmentService adjustmentService;
    private final AuthorizationPolicy authorizationPolicy;

    public SellerInventoryController(
            SellerInventoryQueryService queryService,
            AdjustmentService adjustmentService,
            AuthorizationPolicy authorizationPolicy
    ) {
        this.queryService = Objects.requireNonNull(queryService, "queryService must not be null");
        this.adjustmentService = Objects.requireNonNull(adjustmentService, "adjustmentService must not be null");
        this.authorizationPolicy = Objects.requireNonNull(authorizationPolicy, "authorizationPolicy must not be null");
    }

    @GetMapping
    public ApiResponse<List<SellerInventoryItemResponse>> listInventory(
            @RequestParam(name = "sku_id", required = false) String rawSkuId,
            @RequestParam(name = "product_id", required = false) String rawProductId,
            @RequestParam(name = "status", required = false) String rawStatus,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size
    ) {
        ActorContext actor = authorizationPolicy.requireSellerShopScope();
        UUID shopId = parseRequiredShopUuid(actor.shopScope());
        UUID skuId = parseOptionalUuid(rawSkuId, "sku_id");
        UUID productId = parseOptionalUuid(rawProductId, "product_id");
        InventoryItemStatus status = parseOptionalStatus(rawStatus);

        PagedResult<SellerInventoryItemResponse> result =
                queryService.listShopInventory(shopId, skuId, productId, status, page, size);

        return ApiResponse.paginated(
                result.items(),
                currentRequestId(),
                result.page(),
                result.size(),
                result.total(),
                result.totalPages()
        );
    }

    @PatchMapping("/{skuId}/adjust")
    public ApiResponse<AdjustInventoryResponse> adjustInventory(
            @PathVariable("skuId") String rawSkuId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) AdjustInventoryRequest request
    ) {
        UUID skuId = parseRequiredUuid(rawSkuId, "skuId");
        AdjustInventoryResponse response = adjustmentService.adjustSellerInventory(skuId, idempotencyKey, request);
        return ApiResponse.of(response, currentRequestId());
    }

    private static UUID parseRequiredShopUuid(String shopScope) {
        try {
            return UUID.fromString(shopScope.trim());
        } catch (IllegalArgumentException ex) {
            throw new InventoryException(ErrorCode.INVENTORY_FORBIDDEN, "Invalid seller shop scope");
        }
    }

    private static UUID parseRequiredUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, field + " must be a valid UUID");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, field + " must be a valid UUID");
        }
    }

    private static UUID parseOptionalUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseRequiredUuid(raw, field);
    }

    private static InventoryItemStatus parseOptionalStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return InventoryItemStatus.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "status must be ACTIVE, DISABLED, or ARCHIVED"
            );
        }
    }

    private static String currentRequestId() {
        TraceContext trace = TraceContext.current();
        return trace != null ? trace.requestId() : null;
    }
}