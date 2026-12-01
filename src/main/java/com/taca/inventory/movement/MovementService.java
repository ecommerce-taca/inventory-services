package com.taca.inventory.movement;

import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidV7;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MovementService {

    public static final long MAX_DELTA = 999_999_999L;
    public static final int MAX_REFERENCE_ID_LENGTH = 128;

    private final MovementRepository movementRepository;
    private final Clock clock;

    @Autowired
    public MovementService(MovementRepository movementRepository) {
        this(movementRepository, Clock.systemUTC());
    }

    public MovementService(MovementRepository movementRepository, Clock clock) {
        this.movementRepository = Objects.requireNonNull(movementRepository, "movementRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public StockMovement recordMovement(RecordMovementCommand cmd) {
        if (cmd == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "Movement command must not be null");
        }
        if (cmd.skuId() == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "skuId must not be null");
        }
        if (cmd.reason() == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "reason must not be null");
        }
        if (cmd.source() == null) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "source must not be null");
        }
        if (cmd.referenceId() == null || cmd.referenceId().isBlank()) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "referenceId must not be blank");
        }

        String trimmedReferenceId = cmd.referenceId().trim();
        if (trimmedReferenceId.length() > MAX_REFERENCE_ID_LENGTH) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "referenceId length must not exceed " + MAX_REFERENCE_ID_LENGTH
            );
        }

        if (cmd.deltaAvailable() < -MAX_DELTA || cmd.deltaAvailable() > MAX_DELTA) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "deltaAvailable must be within [-" + MAX_DELTA + ", " + MAX_DELTA + "]"
            );
        }
        if (cmd.deltaReserved() < -MAX_DELTA || cmd.deltaReserved() > MAX_DELTA) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "deltaReserved must be within [-" + MAX_DELTA + ", " + MAX_DELTA + "]"
            );
        }

        UUID id = cmd.id() != null ? cmd.id() : UuidV7.generate();
        Instant occurredAt = cmd.occurredAt() != null ? cmd.occurredAt() : clock.instant();

        StockMovement movement = new StockMovement(
                id,
                cmd.skuId(),
                cmd.reservationId(),
                cmd.orderIntentId(),
                cmd.deltaAvailable(),
                cmd.deltaReserved(),
                cmd.reason(),
                cmd.source(),
                cmd.actorUserId(),
                trimmedReferenceId,
                occurredAt
        );

        return movementRepository.append(movement);
    }

    @Transactional(readOnly = true)
    public ReconciliationResult reconcileBalance(InventoryBalance balance) {
        if (balance == null || balance.skuId() == null) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_INVALID_INPUT,
                    "balance and balance.skuId must not be null"
            );
        }

        MovementTotals totals = movementRepository.sumDeltasBySkuId(balance.skuId());
        boolean matched = totals.sumDeltaAvailable() == balance.qtyAvailable()
                && totals.sumDeltaReserved() == balance.qtyReserved();

        return new ReconciliationResult(
                balance.skuId(),
                balance.qtyAvailable(),
                balance.qtyReserved(),
                totals.sumDeltaAvailable(),
                totals.sumDeltaReserved(),
                matched
        );
    }
}
