package com.taca.inventory.balance;

import com.taca.inventory.common.api.ApiResponse;
import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidBinaryCodec;
import com.taca.inventory.observability.trace.TraceContext;
import com.taca.inventory.reservation.ReservationService;
import com.taca.inventory.reservation.ReservationRepository;
import com.taca.inventory.reservation.dto.ReservationStatusResponse;
import com.taca.inventory.reservation.dto.CommitReservationRequest;
import com.taca.inventory.reservation.dto.CommitReservationResponse;
import com.taca.inventory.reservation.dto.ReleaseReservationRequest;
import com.taca.inventory.reservation.dto.ReleaseReservationResponse;
import com.taca.inventory.reservation.dto.ReserveRequest;
import com.taca.inventory.reservation.dto.ReserveResponse;
import com.taca.inventory.security.ActorContext;
import com.taca.inventory.security.AuthorizationPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/inventory")
public class InventoryController {

    private final BalanceService balanceService;
    private final ReservationService reservationService;
    private final ReservationRepository reservationRepository;
    private final AuthorizationPolicy authorizationPolicy;

    public InventoryController(
            BalanceService balanceService,
            ReservationService reservationService,
            ReservationRepository reservationRepository,
            AuthorizationPolicy authorizationPolicy
    ) {
        this.balanceService = Objects.requireNonNull(balanceService, "balanceService must not be null");
        this.reservationService = Objects.requireNonNull(reservationService, "reservationService must not be null");
        this.reservationRepository = Objects.requireNonNull(reservationRepository, "reservationRepository must not be null");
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

    @PostMapping("/reservations")
    public ResponseEntity<ApiResponse<ReserveResponse>> reserve(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ReserveRequest request
    ) {
        ActorContext actor = authorizationPolicy.requireInternalService();
        ReserveResponse response = reservationService.reserve(idempotencyKey, resolveCallerScope(actor), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response, resolveRequestId()));
    }

    @GetMapping("/reservations/{reservationId}")
    public ApiResponse<ReservationStatusResponse> getReservation(
            @PathVariable("reservationId") String reservationIdRaw
    ) {
        authorizationPolicy.requireInternalService();
        UUID reservationId = UuidBinaryCodec.parseStrict(reservationIdRaw);
        var reservation = reservationRepository.findById(reservationId)
                .orElseThrow(() -> new InventoryException(ErrorCode.INVENTORY_RESERVATION_NOT_FOUND,
                        "Reservation not found"));
        return ApiResponse.of(new ReservationStatusResponse(reservation.id(), reservation.orderId(),
                reservation.status(), reservation.expiresAt(), reservation.committedAt(),
                reservation.releasedAt(), reservation.expiredAt()), resolveRequestId());
    }

    @PostMapping("/reservations/{reservationId}/commit")
    public ApiResponse<CommitReservationResponse> commit(
            @PathVariable("reservationId") String reservationIdRaw,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CommitReservationRequest request
    ) {
        ActorContext actor = authorizationPolicy.requireInternalService();
        UUID reservationId = UuidBinaryCodec.parseStrict(reservationIdRaw);
        CommitReservationResponse response = reservationService.commit(
                reservationId, idempotencyKey, resolveCallerScope(actor), request
        );
        return ApiResponse.of(response, resolveRequestId());
    }

    @PostMapping("/reservations/{reservationId}/release")
    public ApiResponse<ReleaseReservationResponse> release(
            @PathVariable("reservationId") String reservationIdRaw,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ReleaseReservationRequest request
    ) {
        ActorContext actor = authorizationPolicy.requireInternalService();
        UUID reservationId = UuidBinaryCodec.parseStrict(reservationIdRaw);
        ReleaseReservationResponse response = reservationService.release(
                reservationId, idempotencyKey, resolveCallerScope(actor), request
        );
        return ApiResponse.of(response, resolveRequestId());
    }

    private static String resolveCallerScope(ActorContext actor) {
        return "internal:" + (actor.userId() != null && !actor.userId().isBlank() ? actor.userId() : "service");
    }

    private static String resolveRequestId() {
        TraceContext current = TraceContext.current();
        return current != null ? current.requestId() : null;
    }
}
