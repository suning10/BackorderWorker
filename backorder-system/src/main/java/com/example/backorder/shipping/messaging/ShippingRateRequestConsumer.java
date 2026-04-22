package com.example.backorder.shipping.messaging;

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

import java.io.IOException;

/**
 * Async consumer for shipping rate requests.
 *
 * Flow:
 *  1. Receive ShippingRateRequestMessage from shipping.rate.request.queue
 *  2. Call ShippingRateService.getRates() (parallel carrier fan-out + cache)
 *  3. Log the cheapest rate (TODO: publish result / update order)
 *  4. ACK on success; NACK (no requeue) on failure → routes to DLQ
 *
 * Scaled between min-workers and max-workers by the shippingRateListenerContainerFactory.
 * At 70 K packages/day (~0.8/s average), 5 always-on workers is sufficient;
 * the factory scales to 20 during business-hours peaks.
 *
 * Note on TTL: messages expire after 5 minutes (configured on the queue).
 * If a message is picked up after expiry, the carrier rates may be stale —
 * log a warning rather than processing silently.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ShippingRateRequestConsumer {

    private final ShippingRateService shippingRateService;

    @RabbitListener(
        queues = "${shipping.rabbitmq.request-queue}",
        containerFactory = "shippingRateListenerContainerFactory"
    )
    public void consume(
            ShippingRateRequestMessage message,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {

        log.info("[ShippingWorker] Processing rate request correlationId={} from={}  to={}",
                message.getCorrelationId(),
                message.getRequest().getFromAddress().getZip(),
                message.getRequest().getToAddress().getZip());

        try {
            ShippingRateResponse response = shippingRateService.getRates(message.getRequest());

            if (response.getCheapest() != null) {
                log.info("[ShippingWorker] Best rate for correlationId={}: carrier={} service={} price={} ETA={}",
                        message.getCorrelationId(),
                        response.getCheapest().getCarrier(),
                        response.getCheapest().getServiceName(),
                        response.getCheapest().getPrice(),
                        response.getCheapest().getEstimatedDelivery());
            } else {
                log.warn("[ShippingWorker] No qualifying rate found for correlationId={} deadline={}",
                        message.getCorrelationId(),
                        message.getRequest().getRequestedDeliveryDate());
            }

            // TODO: publish result to downstream system or update order record
            // e.g. rabbitTemplate.convertAndSend(resultExchange, resultRoutingKey,
            //          new ShippingRateResultMessage(message.getCorrelationId(), response));

            channel.basicAck(deliveryTag, false);

        } catch (Exception e) {
            log.error("[ShippingWorker] Failed to process correlationId={}: {}",
                    message.getCorrelationId(), e.getMessage(), e);
            // requeue=false → message goes to DLQ after container retry exhaustion
            channel.basicNack(deliveryTag, false, false);
        }
    }
}
