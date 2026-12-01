package com.taca.inventory.balance;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BalanceService {

    public static final long QTY_MIN = 0L;
    public static final long QTY_MAX_PER_SKU = 999_999_999L;
    public static final int MAX_AVAILABILITY_SKUS = 100;

    private final BalanceRepository balanceRepository;
    private final Clock clock;

    @Autowired
    public BalanceService(BalanceRepository balanceRepository) {
        this(balanceRepository, Clock.systemUTC());
    }

    public BalanceService(BalanceRepository balanceRepository, Clock clock) {
        this.balanceRepository = Objects.requireNonNull(balanceRepository, "balanceRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(readOnly = true)
    public List<SkuAvailability> getAvailability(List<UUID> skuIds) {
        if (skuIds == null || skuIds.isEmpty()) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "skuIds must not be empty");
        }
        if (skuIds.size() > MAX_AVAILABILITY_SKUS) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "At most " + MAX_AVAILABILITY_SKUS + " SKU IDs are allowed per request"
            );
        }

        Set<UUID> deduplicated = new LinkedHashSet<>(skuIds.size());
        for (UUID skuId : skuIds) {
            if (skuId == null) {
                throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "SKU ID must not be null");
            }
            deduplicated.add(skuId);
        }

        List<UUID> uniqueIds = List.copyOf(deduplicated);
        List<InventoryBalance> balances = balanceRepository.findAllBySkuIds(uniqueIds);

        Map<UUID, InventoryBalance> balanceBySkuId = new HashMap<>(balances.size());
        for (InventoryBalance balance : balances) {
            balanceBySkuId.put(balance.skuId(), balance);
        }

        Instant asOf = clock.instant();
        List<SkuAvailability> result = new ArrayList<>(uniqueIds.size());
        for (UUID skuId : uniqueIds) {
            InventoryBalance balance = balanceBySkuId.get(skuId);
            if (balance == null) {
                throw new InventoryException(ErrorCode.INVENTORY_SKU_NOT_FOUND, "SKU not found: " + skuId);
            }
            result.add(new SkuAvailability(
                    balance.skuId(),
                    balance.qtyAvailable(),
                    balance.status(),
                    asOf
            ));
        }

        return List.copyOf(result);
    }

    @Transactional
    public InventoryBalance applyBalanceMutation(
            UUID skuId,
            long expectedVersion,
            long deltaAvailable,
            long deltaReserved
    ) {
        return applyBalanceMutationInternal(
                skuId,
                expectedVersion,
                deltaAvailable,
                deltaReserved,
                ErrorCode.INVENTORY_STOCK_INSUFFICIENT
        );
    }

    @Transactional
    public InventoryBalance reserveBalance(UUID skuId, long expectedVersion, long quantity) {
        requirePositiveQuantity(quantity);
        return applyBalanceMutation(skuId, expectedVersion, -quantity, quantity);
    }

    @Transactional
    public InventoryBalance commitBalance(UUID skuId, long expectedVersion, long quantity) {
        requirePositiveQuantity(quantity);
        return applyBalanceMutation(skuId, expectedVersion, 0L, -quantity);
    }

    @Transactional
    public InventoryBalance releaseBalance(UUID skuId, long expectedVersion, long quantity) {
        requirePositiveQuantity(quantity);
        return applyBalanceMutation(skuId, expectedVersion, quantity, -quantity);
    }

    @Transactional
    public InventoryBalance releaseCommittedBalance(UUID skuId, long expectedVersion, long quantity) {
        requirePositiveQuantity(quantity);
        return applyBalanceMutation(skuId, expectedVersion, quantity, 0L);
    }

    @Transactional
    public InventoryBalance adjustAvailable(UUID skuId, long expectedVersion, long deltaAvailable) {
        if (deltaAvailable == 0L) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "Adjustment delta must be non-zero"
            );
        }
        return applyBalanceMutationInternal(
                skuId,
                expectedVersion,
                deltaAvailable,
                0L,
                ErrorCode.INVENTORY_ADJUSTMENT_INVALID
        );
    }

    private InventoryBalance applyBalanceMutationInternal(
            UUID skuId,
            long expectedVersion,
            long deltaAvailable,
            long deltaReserved,
            ErrorCode underflowErrorCode
    ) {
        if (skuId == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "SKU ID must not be null");
        }
        if (expectedVersion < 0L) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "Expected version must be non-negative"
            );
        }

        InventoryBalance current = balanceRepository.findBySkuId(skuId)
                .orElseThrow(() -> new InventoryException(
                        ErrorCode.INVENTORY_SKU_NOT_FOUND,
                        "SKU not found: " + skuId
                ));

        final long newAvailable;
        final long newReserved;
        try {
            newAvailable = Math.addExact(current.qtyAvailable(), deltaAvailable);
            newReserved = Math.addExact(current.qtyReserved(), deltaReserved);
        } catch (ArithmeticException ex) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "Balance calculation overflowed"
            );
        }

        if (newAvailable > QTY_MAX_PER_SKU || newReserved > QTY_MAX_PER_SKU) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "Resulting balance exceeds maximum allowed per SKU (" + QTY_MAX_PER_SKU + ")"
            );
        }
        if (newAvailable < QTY_MIN || newReserved < QTY_MIN) {
            throw new InventoryException(
                    underflowErrorCode,
                    "Resulting balance cannot be negative"
            );
        }

        final int updated;
        try {
            updated = balanceRepository.compareAndSetBalance(
                    skuId,
                    expectedVersion,
                    newAvailable,
                    newReserved
            );
        } catch (DeadlockLoserDataAccessException ex) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                    "Deadlock detected while updating inventory balance"
            );
        } catch (CannotAcquireLockException ex) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE,
                    "Could not acquire database lock for inventory balance"
            );
        } catch (PessimisticLockingFailureException | QueryTimeoutException ex) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_DEPENDENCY_UNAVAILABLE,
                    "Inventory database temporarily unavailable"
            );
        }

        if (updated == 0) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                    "Inventory balance version conflict for SKU: " + skuId
            );
        }

        return new InventoryBalance(
                current.id(),
                current.skuId(),
                current.productId(),
                current.shopId(),
                current.sellerSku(),
                current.status(),
                newAvailable,
                newReserved,
                expectedVersion + 1L,
                current.sourceVersion(),
                current.createdAt(),
                clock.instant()
        );
    }

    private static void requirePositiveQuantity(long quantity) {
        if (quantity <= 0L) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "Quantity must be positive"
            );
        }
    }
}
