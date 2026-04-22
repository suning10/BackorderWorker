package com.example.backorder.messaging;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Publishes restock events to RabbitMQ.
 * Replaces Spring's synchronous ApplicationEventPublisher.
 *
 * The message is durable: RabbitMQ persists it to disk, so it survives
 * broker restarts and app crashes between publish and consume.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class InventoryEventPublisher {

    private final RabbitTemplate rabbitTemplate;

    @Value("${app.rabbitmq.exchange}")
    private String exchange;

    @Value("${app.rabbitmq.routing-key}")
    private String routingKey;

    public void publishRestock(Long productId, int previousStock, int newStock) {
        InventoryRestockedMessage message = new InventoryRestockedMessage(
                productId, previousStock, newStock, Instant.now(), 0);

        rabbitTemplate.convertAndSend(exchange, routingKey, message);

        log.info("Published restock event to RabbitMQ: productId={}, stock {} -> {}",
                productId, previousStock, newStock);
    }
}
