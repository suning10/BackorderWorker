package com.example.backorder.messaging;

import com.rabbitmq.client.Channel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Monitors the dead-letter queue.
 *
 * Messages land here after exhausting all retry attempts in the main queue.
 * This listener logs them for ops visibility. In production you'd also:
 *   - Alert on-call via PagerDuty / OpsGenie
 *   - Store to a "failed_allocations" DB table for manual replay
 *   - Expose a /api/admin/dlq/replay endpoint to re-publish after fixing root cause
 */
@Component
@Slf4j
public class DeadLetterQueueMonitor {

    @RabbitListener(queues = "${app.rabbitmq.dlq}")
    public void onDeadLetter(
            InventoryRestockedMessage message,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {

        log.error("""
                [DLQ] Message failed all retries and landed in dead-letter queue.
                  productId    : {}
                  previousStock: {}
                  newStock     : {}
                  detectedAt   : {}
                  attempts     : {}
                Action required: investigate allocation failure and replay manually.
                """,
                message.getProductId(),
                message.getPreviousStock(),
                message.getNewStock(),
                message.getDetectedAt(),
                message.getAttemptCount());

        // ACK the DLQ message — we've logged it. Without this, it re-queues here forever.
        channel.basicAck(deliveryTag, false);

        // TODO: persist to failed_allocations table or fire an alert
    }
}
