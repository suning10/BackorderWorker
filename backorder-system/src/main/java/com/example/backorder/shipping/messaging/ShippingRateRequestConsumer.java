package com.example.backorder.shipping.messaging;

import com.example.backorder.model.Order;
import com.example.backorder.model.OrderStatus;
import com.example.backorder.repository.OrderRepository;
import com.example.backorder.shipping.model.CarrierRate;
import com.example.backorder.shipping.model.ShippingRateRequestMessage;
import com.example.backorder.shipping.model.ShippingRateResponse;
import com.example.backorder.shipping.service.ShippingRateService;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.Instant;

/**
 * Async consumer for shipping rate requests.
 *
 * Flow:
 *  1. Receive ShippingRateRequestMessage (contains ShipmentRequest + optional orderId)
 *  2. Call ShippingRateService.getRates() — parallel carrier fan-out + cache
 *  3. If a qualifying rate is found:
 *       a. TODO: call carrier label API → get real trackingNumber + label PDF
 *       b. Write carrier, service, cost, trackingNumber to Order
 *       c. Transition Order status: FULFILLED → LABEL_GENERATED
 *  4. ACK on success; NACK (no requeue) on failure → DLQ
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ShippingRateRequestConsumer {

    private final ShippingRateService shippingRateService;
    private final OrderRepository orderRepository;

    @RabbitListener(
        queues = "${shipping.rabbitmq.request-queue}",
        containerFactory = "shippingRateListenerContainerFactory"
    )
    @Transactional
    public void consume(
            ShippingRateRequestMessage message,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {

        log.info("[ShippingWorker] Processing correlationId={} orderId={} {} → {}",
                message.getCorrelationId(),
                message.getOrderId(),
                message.getRequest().getFromAddress().getZip(),
                message.getRequest().getToAddress().getZip());

        try {
            ShippingRateResponse response = shippingRateService.getRates(message.getRequest());
            CarrierRate winner = response.getCheapest();

            if (winner == null) {
                log.warn("[ShippingWorker] No qualifying rate for correlationId={} deadline={}",
                        message.getCorrelationId(),
                        message.getRequest().getRequestedDeliveryDate());
            } else {
                log.info("[ShippingWorker] Selected carrier={} service={} price={} ETA={}",
                        winner.getCarrier(), winner.getServiceName(),
                        winner.getPrice(), winner.getEstimatedDelivery());

                // TODO: replace stub with real carrier label API call
                // LabelResult label = labelService.generateLabel(message.getRequest(), winner);
                // String trackingNumber = label.getTrackingNumber();
                // store label PDF: labelStore.save(message.getOrderId(), label.getPdf());
                String trackingNumber = "STUB-" + winner.getCarrier() + "-" + message.getCorrelationId();

                if (message.getOrderId() != null) {
                    updateOrder(message.getOrderId(), winner, trackingNumber);
                }
            }

            channel.basicAck(deliveryTag, false);

        } catch (Exception e) {
            log.error("[ShippingWorker] Failed correlationId={}: {}",
                    message.getCorrelationId(), e.getMessage(), e);
            channel.basicNack(deliveryTag, false, false);
        }
    }

    private void updateOrder(Long orderId, CarrierRate winner, String trackingNumber) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalStateException("Order not found: " + orderId));

        order.setShippingCarrier(winner.getCarrier().name());
        order.setShippingService(winner.getServiceName());
        order.setShippingCost(winner.getPrice());
        order.setTrackingNumber(trackingNumber);
        order.setLabelGeneratedAt(Instant.now());
        order.setStatus(OrderStatus.LABEL_GENERATED);

        orderRepository.save(order);

        log.info("[ShippingWorker] Order {} updated → LABEL_GENERATED tracking={}",
                orderId, trackingNumber);
    }
}
