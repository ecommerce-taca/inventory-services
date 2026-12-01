package com.taca.inventory.adjustment;

import com.taca.inventory.adjustment.dto.AdjustInventoryRequest;
import com.taca.inventory.adjustment.dto.AdjustInventoryResponse;
import com.taca.inventory.balance.BalanceRepository;
import com.taca.inventory.balance.BalanceService;
import com.taca.inventory.balance.InventoryBalance;
import com.taca.inventory.balance.InventoryItemStatus;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.idempotency.IdempotencyService;
import com.taca.inventory.movement.MovementReason;
import com.taca.inventory.movement.MovementService;
import com.taca.inventory.movement.RecordMovementCommand;
import com.taca.inventory.movement.StockAdjustmentSource;
import com.taca.inventory.movement.StockMovement;
import com.taca.inventory.observability.trace.TraceContext;
import com.taca.inventory.outbox.OutboxEventType;
import com.taca.inventory.outbox.OutboxService;
import com.taca.inventory.reservation.dto.OutboxPayloads;
import com.taca.inventory.security.ActorContext;
import com.taca.inventory.security.AuthorizationPolicy;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class AdjustmentService {

    public static final String OP_ADJUST = "ADJUST";
    public static final long MAX_DELTA = BalanceService.QTY_MAX_PER_SKU;
    public static final int MAX_REASON_LENGTH = 255;
    private static final String AGG_INVENTORY_ITEM = "INVENTORY_ITEM";

    private final BalanceRepository balanceRepository;
    private final BalanceService balanceService;
    private final MovementService movementService;
    private final InventoryAuditRepository auditRepository;
    private final OutboxService outboxService;
    private final IdempotencyService idempotencyService;
    private final AuthorizationPolicy authorizationPolicy;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public AdjustmentService(
            BalanceRepository balanceRepository,
            BalanceService balanceService,
            MovementService movementService,
            InventoryAuditRepository auditRepository,
            OutboxService outboxService,
            IdempotencyService idempotencyService,
            AuthorizationPolicy authorizationPolicy,
            PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper
    ) {
        this(
                balanceRepository,
                balanceService,
                movementService,
                auditRepository,
                outboxService,
                idempotencyService,
                authorizationPolicy,
                new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager must not be null")),
                objectMapper,
                Clock.systemUTC()
        );
    }

    public AdjustmentService(
            BalanceRepository balanceRepository,
            BalanceService balanceService,
            MovementService movementService,
            InventoryAuditRepository auditRepository,
            OutboxService outboxService,
            IdempotencyService idempotencyService,
            AuthorizationPolicy authorizationPolicy,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.balanceRepository = Objects.requireNonNull(balanceRepository, "balanceRepository must not be null");
        this.balanceService = Objects.requireNonNull(balanceService, "balanceService must not be null");
        this.movementService = Objects.requireNonNull(movementService, "movementService must not be null");
        this.auditRepository = Objects.requireNonNull(auditRepository, "auditRepository must not be null");
        this.outboxService = Objects.requireNonNull(outboxService, "outboxService must not be null");
        this.idempotencyService = Objects.requireNonNull(idempotencyService, "idempotencyService must not be null");
        this.authorizationPolicy = Objects.requireNonNull(authorizationPolicy, "authorizationPolicy must not be null");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public AdjustInventoryResponse adjustSellerInventory(
            UUID skuId,
            String idempotencyKey,
            AdjustInventoryRequest request
    ) {
        ActorContext actor = authorizationPolicy.requireSellerShopScope();
        String validatedKey = validateIdempotencyKey(idempotencyKey);
        validateRequest(skuId, request);

        String trimmedReason = request.reason().trim();
        String callerScope = "SELLER:" + actor.shopScope();
        Map<String, Object> hashPayload = new LinkedHashMap<>();
        hashPayload.put("sku_id", skuId.toString());
        hashPayload.put("delta_available", request.deltaAvailable());
        hashPayload.put("reason", trimmedReason);
        hashPayload.put("version", request.version());
        String requestHash = idempotencyService.computeRequestHash(hashPayload);

        try {
            return transactionTemplate.execute(status -> executeAdjustment(
                    skuId,
                    validatedKey,
                    callerScope,
                    requestHash,
                    request.deltaAvailable(),
                    trimmedReason,
                    request.version(),
                    actor
            ));
        } catch (DuplicateKeyException ex) {
            Optional<IdempotencyService.CachedResponse> replay =
                    idempotencyService.resolveDuplicateKeyConflict(validatedKey, OP_ADJUST, callerScope, requestHash, clock.instant());
            if (replay.isPresent()) {
                return deserializeResponse(replay.get().responseSnapshot());
            }
            throw new InventoryException(
                    ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                    "Concurrent duplicate adjustment detected"
            );
        }
    }

    private AdjustInventoryResponse executeAdjustment(
            UUID skuId,
            String idempotencyKey,
            String callerScope,
            String requestHash,
            long deltaAvailable,
            String reason,
            long expectedVersion,
            ActorContext actor
    ) {
        Optional<IdempotencyService.CachedResponse> cached =
                idempotencyService.checkOrEvictExpired(idempotencyKey, OP_ADJUST, callerScope, requestHash, clock.instant());
        if (cached.isPresent()) {
            return deserializeResponse(cached.get().responseSnapshot());
        }

        InventoryBalance current = balanceRepository.findBySkuId(skuId)
                .orElseThrow(() -> new InventoryException(
                        ErrorCode.INVENTORY_SKU_NOT_FOUND,
                        "SKU not found: " + skuId
                ));

        // Enforce shop-scope ownership BEFORE status/version/quantity checks to prevent cross-shop IDOR probing
        authorizationPolicy.requireSellerShopScope(current.shopId().toString());

        if (current.status() != InventoryItemStatus.ACTIVE) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_SKU_DISABLED,
                    "SKU is not ACTIVE: " + skuId
            );
        }
        if (current.version() != expectedVersion) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_CONCURRENCY_CONFLICT,
                    "Version mismatch for SKU " + skuId
            );
        }

        long resultingAvailable;
        try {
            resultingAvailable = Math.addExact(current.qtyAvailable(), deltaAvailable);
        } catch (ArithmeticException ex) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "Resulting available quantity overflows bounds"
            );
        }
        if (resultingAvailable < 0L) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_STOCK_INSUFFICIENT,
                    "Adjustment would make available quantity negative"
            );
        }
        if (resultingAvailable > BalanceService.QTY_MAX_PER_SKU) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "Adjustment exceeds maximum quantity per SKU"
            );
        }

        InventoryBalance updated = balanceService.adjustAvailable(skuId, expectedVersion, deltaAvailable);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UUID actorUserUuid = parseUuidOrNull(actor.userId());

        StockMovement movement = movementService.recordMovement(new RecordMovementCommand(
                null,
                skuId,
                null,
                null,
                deltaAvailable,
                0L,
                MovementReason.ADJUSTMENT,
                StockAdjustmentSource.SELLER,
                actorUserUuid,
                idempotencyKey,
                now
        ));

        TraceContext trace = TraceContext.current();
        auditRepository.insert(new InventoryAuditRecord(
                UuidV7.generate(),
                actorUserUuid,
                resolveActorRole(actor),
                current.shopId(),
                skuId,
                OP_ADJUST,
                reason,
                serializeSummary(current),
                serializeSummary(updated),
                trace != null ? trace.traceId() : null,
                trace != null ? trace.requestId() : null,
                now
        ));

        outboxService.enqueue(
                AGG_INVENTORY_ITEM,
                skuId,
                OutboxEventType.STOCK_SNAPSHOT_UPDATED,
                OutboxPayloads.StockSnapshotUpdated.from(updated, now)
        );
        outboxService.enqueue(
                AGG_INVENTORY_ITEM,
                skuId,
                OutboxEventType.INVENTORY_ADJUSTED,
                new OutboxPayloads.InventoryAdjusted(
                        skuId,
                        current.shopId(),
                        deltaAvailable,
                        reason,
                        actorUserUuid,
                        movement.id(),
                        updated.version(),
                        now
                )
        );

        AdjustInventoryResponse response = new AdjustInventoryResponse(
                updated.skuId(),
                updated.qtyAvailable(),
                updated.qtyReserved(),
                updated.version()
        );
        idempotencyService.saveCompleted(idempotencyKey, OP_ADJUST, callerScope, requestHash, 200, objectMapper.writeValueAsString(response), now);
        return response;
    }

    private String validateIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.trim().length() > IdempotencyService.MAX_KEY_LENGTH) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "Idempotency-Key header is required and must be <= " + IdempotencyService.MAX_KEY_LENGTH + " chars"
            );
        }
        return key.trim();
    }

    private static void validateRequest(UUID skuId, AdjustInventoryRequest request) {
        if (skuId == null || request == null) {
            throw new InventoryException(ErrorCode.INVENTORY_ADJUSTMENT_INVALID, "skuId and request body are required");
        }
        if (request.deltaAvailable() == null || request.deltaAvailable() == 0L
                || Math.abs(request.deltaAvailable()) > MAX_DELTA) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "delta_available must be non-zero and within [-" + MAX_DELTA + ", " + MAX_DELTA + "]"
            );
        }
        if (request.reason() == null || request.reason().isBlank() || request.reason().trim().length() > MAX_REASON_LENGTH) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "reason is required and must be <= " + MAX_REASON_LENGTH + " characters"
            );
        }
        if (request.version() == null || request.version() < 1L) {
            throw new InventoryException(
                    ErrorCode.INVENTORY_ADJUSTMENT_INVALID,
                    "version is required and must be >= 1"
            );
        }
    }

    private String serializeSummary(InventoryBalance balance) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("available_qty", balance.qtyAvailable());
        summary.put("reserved_qty", balance.qtyReserved());
        summary.put("version", balance.version());
        summary.put("status", balance.status().name());
        return objectMapper.writeValueAsString(summary);
    }

    private AdjustInventoryResponse deserializeResponse(String json) {
        return objectMapper.readValue(json, AdjustInventoryResponse.class);
    }

    private static String resolveActorRole(ActorContext actor) {
        if (actor.hasRole("SELLER")) {
            return "SELLER";
        }
        if (actor.hasRole("SELLER_STAFF")) {
            return "SELLER_STAFF";
        }
        return "SELLER";
    }

    private static UUID parseUuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}