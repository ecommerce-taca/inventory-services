package com.taca.inventory.reservation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.observability.trace.KafkaTracePropagator;
import com.taca.inventory.reservation.dto.ReleaseReservationRequest;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class OrderCancelledConsumerTest {

    private ReservationService reservationService;
    private ReservationRepository reservationRepository;
    private OrderCancelledConsumer consumer;

    @BeforeEach
    void setUp() {
        reservationService = mock(ReservationService.class);
        reservationRepository = mock(ReservationRepository.class);
        consumer = new OrderCancelledConsumer(
                reservationService,
                reservationRepository,
                new KafkaTracePropagator(),
                new ObjectMapper()
        );
    }

    @Test
    void iInt05_duplicateOrAlreadyReleasedOrderCancelIsIdempotentNoOp() {
        UUID reservationId = UuidV7.generate();
        UUID orderId = UuidV7.generate();
        when(reservationService.release(
                eq(reservationId),
                eq("order-cancel:" + orderId),
                eq("KAFKA_ORDER_CANCEL"),
                any(ReleaseReservationRequest.class)
        )).thenThrow(new InventoryException(ErrorCode.INVENTORY_RESERVATION_STATE_INVALID, "already released"));

        consumer.handleOrderCancelled(new OrderCancelledEvent("order.cancelled", reservationId, orderId, "buyer_cancel"));

        verify(reservationService).release(
                eq(reservationId),
                eq("order-cancel:" + orderId),
                eq("KAFKA_ORDER_CANCEL"),
                eq(new ReleaseReservationRequest("buyer_cancel"))
        );
    }

    @Test
    void iInt05_resolvesReservationByOrderIdWhenReservationIdOmitted() {
        UUID reservationId = UuidV7.generate();
        UUID orderId = UuidV7.generate();
        Instant now = Instant.now();
        when(reservationRepository.findByOrderId(orderId)).thenReturn(Optional.of(
                new StockReservation(
                        reservationId, UuidV7.generate(), orderId, "k",
                        ReservationStatus.COMMITTED, now.plusSeconds(600),
                        now, null, null, null, now, now
                )
        ));

        consumer.handleOrderCancelled(new OrderCancelledEvent("order.cancelled", null, orderId, "vnpay_timeout"));

        verify(reservationService).release(
                eq(reservationId),
                eq("order-cancel:" + orderId),
                eq("KAFKA_ORDER_CANCEL"),
                eq(new ReleaseReservationRequest("vnpay_timeout"))
        );
    }

    @Test
    void ignoresEventMissingBothIds() {
        consumer.handleOrderCancelled(new OrderCancelledEvent("order.cancelled", null, null, "noop"));
        verifyNoInteractions(reservationService, reservationRepository);
    }

    @Test
    void acceptsOrderEnvelopeWithNestedPayload() {
        UUID reservationId = UuidV7.generate();
        UUID orderId = UuidV7.generate();
        String value = "{\"event_type\":\"order.cancelled\",\"payload\":{\"reservation_id\":\""
                + reservationId + "\",\"order_id\":\"" + orderId
                + "\",\"reason\":\"STOCK_FAILURE\"}}";
        consumer.onMessage(new ConsumerRecord<>("order.events.v1", 0, 0, orderId.toString(), value));

        verify(reservationService).release(reservationId, "order-cancel:" + orderId,
                "KAFKA_ORDER_CANCEL", new ReleaseReservationRequest("STOCK_FAILURE"));
    }
}
