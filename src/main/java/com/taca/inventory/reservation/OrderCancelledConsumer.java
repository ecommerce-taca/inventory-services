package com.taca.inventory.reservation;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.observability.trace.KafkaTracePropagator;
import com.taca.inventory.observability.trace.TraceContext;
import com.taca.inventory.reservation.dto.ReleaseReservationRequest;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class OrderCancelledConsumer {

    private static final Logger log = LoggerFactory.getLogger(OrderCancelledConsumer.class);
    public static final String EVENT_ORDER_CANCELLED = "order.cancelled";
    public static final String CALLER_SCOPE = "KAFKA_ORDER_CANCEL";

    private final ReservationService reservationService;
    private final ReservationRepository reservationRepository;
    private final KafkaTracePropagator tracePropagator;
    private final ObjectMapper objectMapper;

    public OrderCancelledConsumer(
            ReservationService reservationService,
            ReservationRepository reservationRepository,
            KafkaTracePropagator tracePropagator,
            ObjectMapper objectMapper
    ) {
        this.reservationService = Objects.requireNonNull(reservationService, "reservationService must not be null");
        this.reservationRepository = Objects.requireNonNull(reservationRepository, "reservationRepository must not be null");
        this.tracePropagator = Objects.requireNonNull(tracePropagator, "tracePropagator must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @KafkaListener(
            topics = "${inventory.kafka.topics.order-events:order.events.v1}",
            groupId = "${spring.kafka.consumer.group-id:inventory-service-group}"
    )
    public void onMessage(ConsumerRecord<String, String> record) {
        if (record == null || record.value() == null || record.value().isBlank()) {
            return;
        }
        TraceContext previous = TraceContext.current();
        TraceContext.set(tracePropagator.extract(record.headers()));
        try {
            var root = objectMapper.readTree(record.value());
            var body = root.path("payload").isObject() ? root.path("payload") : root;
            OrderCancelledEvent parsed = objectMapper.readValue(body.toString(), OrderCancelledEvent.class);
            String eventType = (root.path("event_type").isTextual() && !root.path("event_type").asText().isBlank())
                    ? root.path("event_type").asText()
                    : readHeader(record, "event_type");
            if (eventType != null && !EVENT_ORDER_CANCELLED.equals(eventType.trim())) {
                return;
            }
            handleOrderCancelled(new OrderCancelledEvent(eventType, parsed.reservationId(),
                    parsed.orderId(), parsed.reason()));
        } catch (Exception ex) {
            log.warn("Failed to process order.cancelled event error={}", ex.getClass().getSimpleName());
        } finally {
            TraceContext.set(previous);
        }
    }

    public void handleOrderCancelled(OrderCancelledEvent event) {
        if (event == null || (event.reservationId() == null && event.orderId() == null)) {
            log.warn("Ignoring order.cancelled event missing reservation_id and order_id");
            return;
        }

        UUID reservationId = event.reservationId();
        if (reservationId == null) {
            Optional<StockReservation> found = reservationRepository.findByOrderId(event.orderId());
            if (found.isEmpty()) {
                log.debug("No reservation found for order_id={}; treating order.cancelled as no-op", event.orderId());
                return;
            }
            reservationId = found.get().id();
        }

        String idempotencyKey = "order-cancel:" + (event.orderId() != null ? event.orderId() : reservationId);
        String reason = (event.reason() == null || event.reason().isBlank())
                ? "order_cancelled_reconciliation"
                : event.reason().trim();

        try {
            reservationService.release(
                    reservationId,
                    idempotencyKey,
                    CALLER_SCOPE,
                    new ReleaseReservationRequest(reason)
            );
        } catch (InventoryException ex) {
            if (ex.getErrorCode() == ErrorCode.INVENTORY_RESERVATION_STATE_INVALID
                    || ex.getErrorCode() == ErrorCode.INVENTORY_RESERVATION_NOT_FOUND) {
                log.debug("Idempotent no-op for order.cancelled reservation_id={} code={}",
                        reservationId, ex.getErrorCode());
                return;
            }
            throw ex;
        }
    }

    private static String readHeader(ConsumerRecord<String, String> record, String name) {
        Header h = record.headers().lastHeader(name);
        return (h != null && h.value() != null) ? new String(h.value(), StandardCharsets.UTF_8) : null;
    }
}
