package com.taca.inventory.balance;

import com.taca.inventory.common.api.ApiResponse;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidBinaryCodec;
import com.taca.inventory.observability.trace.TraceContext;
import com.taca.inventory.security.AuthorizationPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/inventory")
public class InventoryController {

    private final BalanceService balanceService;
    private final AuthorizationPolicy authorizationPolicy;

    public InventoryController(
            BalanceService balanceService,
            AuthorizationPolicy authorizationPolicy
    ) {
        this.balanceService = Objects.requireNonNull(balanceService, "balanceService must not be null");
        this.authorizationPolicy = Objects.requireNonNull(authorizationPolicy, "authorizationPolicy must not be null");
    }

    @GetMapping("/availability")
    public ApiResponse<List<SkuAvailability>> getAvailability(
            @RequestParam(name = "sku_ids", required = false) List<String> rawSkuIds
    ) {
        authorizationPolicy.requireInternalService();

        if (rawSkuIds == null || rawSkuIds.isEmpty()) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "sku_ids query parameter is required");
        }

        List<UUID> parsedIds = new ArrayList<>();
        for (String rawParam : rawSkuIds) {
            if (rawParam == null || rawParam.isEmpty()) {
                throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "sku_ids must not contain empty values");
            }
            String[] segments = rawParam.split(",", BalanceService.MAX_AVAILABILITY_SKUS + 2);
            for (String segment : segments) {
                if (parsedIds.size() >= BalanceService.MAX_AVAILABILITY_SKUS) {
                    throw new InventoryException(
                            ErrorCode.INVENTORY_INVALID_INPUT,
                            "At most " + BalanceService.MAX_AVAILABILITY_SKUS + " SKU IDs are allowed per request"
                    );
                }
                parsedIds.add(UuidBinaryCodec.parseStrict(segment));
            }
        }

        List<SkuAvailability> availability = balanceService.getAvailability(parsedIds);
        return ApiResponse.of(availability, resolveRequestId());
    }

    private static String resolveRequestId() {
        TraceContext current = TraceContext.current();
        return current != null ? current.requestId() : null;
    }
}
