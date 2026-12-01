package com.taca.inventory.adjustment;

import com.taca.inventory.adjustment.dto.PagedResult;
import com.taca.inventory.adjustment.dto.SellerInventoryItemResponse;
import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SellerInventoryQueryService {

    public static final int DEFAULT_PAGE = 1;
    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 100;

    private final BalanceRepository balanceRepository;
    private final long lowStockThreshold;

    public SellerInventoryQueryService(
            BalanceRepository balanceRepository,
            @Value("${inventory.low-stock-threshold:5}") long lowStockThreshold
    ) {
        this.balanceRepository = Objects.requireNonNull(balanceRepository, "balanceRepository must not be null");
        this.lowStockThreshold = Math.max(0L, lowStockThreshold);
    }

    @Transactional(readOnly = true)
    public PagedResult<SellerInventoryItemResponse> listShopInventory(
            UUID shopId,
            UUID skuId,
            UUID productId,
            InventoryItemStatus status,
            int page,
            int size
    ) {
        if (shopId == null) {
            throw new InventoryException(ErrorCode.INVENTORY_FORBIDDEN, "Seller shop scope is required");
        }
        if (page < 1) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "page must be >= 1");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "size must be between 1 and " + MAX_SIZE);
        }

        int offset = (page - 1) * size;
        long total = balanceRepository.countByShop(shopId, skuId, productId, status);
        if (total == 0L || offset >= total) {
            return PagedResult.of(List.of(), page, size, total);
        }

        List<SellerInventoryItemResponse> items = balanceRepository
                .findPageByShop(shopId, skuId, productId, status, size, offset)
                .stream()
                .map(this::toResponse)
                .toList();
        return PagedResult.of(items, page, size, total);
    }

    private SellerInventoryItemResponse toResponse(InventoryBalance balance) {
        return new SellerInventoryItemResponse(
                balance.skuId(),
                balance.productId(),
                balance.sellerSku(),
                balance.qtyAvailable(),
                balance.qtyReserved(),
                balance.status(),
                balance.qtyAvailable() <= lowStockThreshold,
                balance.version(),
                balance.updatedAt()
        );
    }
}