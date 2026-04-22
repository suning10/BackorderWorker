package com.example.backorder.messaging;

import com.example.backorder.config.StrategyResolver;
import com.example.backorder.model.*;
import com.example.backorder.repository.BackorderEntryRepository;
import com.example.backorder.repository.OrderRepository;
import com.example.backorder.repository.ProductRepository;
import com.example.backorder.service.NotificationService;
import com.example.backorder.strategy.Allocation;
import com.example.backorder.strategy.FulfillmentStrategy;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.util.List;

/**
 * Backorder worker consumer.
 *
 * Spring AMQP scales this listener between min-workers and max-workers
 * (configured in RabbitMqConfig) based on queue depth — that's the
 * "run on demand" behaviour.
 *
 * Manual ACK pattern:
 *   - basicAck  on success  → message removed from queue
 *   - basicNack on failure  → message re-queued or routed to DLQ after max retries
 *
 * Idempotency:
 *   The DB pessimistic lock (SELECT FOR UPDATE) ensures two workers racing on
 *   the same productId produce correct results — one waits, the other
 *   processes with fresh stock figures.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class BackorderWorkerConsumer {

    private final ProductRepository productRepository;
    private final BackorderEntryRepository backorderEntryRepository;
    private final OrderRepository orderRepository;
    private final StrategyResolver strategyResolver;
    private final NotificationService notificationService;

    @RabbitListener(
        queues = "${app.rabbitmq.queue}",
        containerFactory = "rabbitListenerContainerFactory"
    )
    @Transactional
    public void consume(
            InventoryRestockedMessage message,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {

        log.info("[Worker] Received restock message: productId={}, attempt={}",
                message.getProductId(), message.getAttemptCount());

        try {
            processAllocation(message.getProductId(), message.getNewStock());
            // Success — ACK removes message from queue
            channel.basicAck(deliveryTag, false);
            log.info("[Worker] ACK: allocation complete for productId={}", message.getProductId());

        } catch (Exception e) {
            log.error("[Worker] Allocation failed for productId={}: {}", message.getProductId(), e.getMessage(), e);
            // NACK with requeue=false → RabbitMQ routes to DLQ after max-attempts
            channel.basicNack(deliveryTag, false, false);
        }
    }

    private void processAllocation(Long productId, int incomingStock) {
        // 1. Pessimistic lock — prevents double-allocation by concurrent workers
        Product product = productRepository.findByIdForUpdate(productId)
                .orElseThrow(() -> new IllegalStateException("Product not found: " + productId));

        int availableStock = product.getAvailableStock();
        if (availableStock <= 0) {
            log.info("[Worker] No available stock for productId={}, nothing to allocate.", productId);
            return;
        }

        // 2. Fetch active backorder queue
        List<BackorderEntry> queue = backorderEntryRepository.findActiveQueueForProduct(productId);
        if (queue.isEmpty()) {
            log.info("[Worker] No backorders waiting for productId={}", productId);
            return;
        }

        // 3. Run strategy
        FulfillmentStrategy strategy = strategyResolver.resolve(product.getDefaultStrategy());
        List<Allocation> allocations = strategy.allocate(queue, availableStock);

        // 4. Apply allocations atomically within this transaction
        int totalAllocated = 0;
        for (Allocation allocation : allocations) {
            BackorderEntry entry = allocation.getEntry();
            int qty = allocation.getQuantity();

            entry.setQuantityFulfilled(entry.getQuantityFulfilled() + qty);
            totalAllocated += qty;

            boolean fullySatisfied = entry.quantityRemaining() == 0;
            entry.setStatus(fullySatisfied ? BackorderStatus.ALLOCATED : BackorderStatus.PARTIALLY_FULFILLED);
            backorderEntryRepository.save(entry);

            updateOrderStatus(entry);
            sendNotification(entry, qty, fullySatisfied);

            log.info("[Worker] Allocated {} units → backorderEntry={} (order={}) status={}",
                    qty, entry.getId(), entry.getOrderId(), entry.getStatus());
        }

        // 5. Deduct from product stock
        product.setAvailableStock(availableStock - totalAllocated);
        productRepository.save(product);

        log.info("[Worker] Done. productId={} allocated={} remainingStock={}",
                productId, totalAllocated, product.getAvailableStock());
    }

    private void updateOrderStatus(BackorderEntry entry) {
        orderRepository.findById(entry.getOrderId()).ifPresent(order -> {
            List<BackorderEntry> allEntries = backorderEntryRepository.findByOrderId(order.getId());
            boolean allAllocated = allEntries.stream().allMatch(e -> e.getStatus() == BackorderStatus.ALLOCATED);
            boolean anyAllocated = allEntries.stream().anyMatch(e ->
                    e.getStatus() == BackorderStatus.ALLOCATED || e.getStatus() == BackorderStatus.PARTIALLY_FULFILLED);

            if (allAllocated)       order.setStatus(OrderStatus.FULFILLED);
            else if (anyAllocated)  order.setStatus(OrderStatus.PARTIALLY_FULFILLED);
            orderRepository.save(order);
        });
    }

    private void sendNotification(BackorderEntry entry, int qty, boolean fullySatisfied) {
        orderRepository.findById(entry.getOrderId()).ifPresent(order -> {
            if (fullySatisfied) notificationService.notifyFulfilled(order, entry);
            else                notificationService.notifyPartiallyFulfilled(order, entry, qty);
        });
    }
}
