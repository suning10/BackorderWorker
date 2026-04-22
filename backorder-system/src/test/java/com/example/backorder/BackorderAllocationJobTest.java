package com.example.backorder;

import com.example.backorder.messaging.BackorderWorkerConsumer;
import com.example.backorder.messaging.InventoryRestockedMessage;
import com.example.backorder.model.*;
import com.example.backorder.repository.BackorderEntryRepository;
import com.example.backorder.repository.OrderRepository;
import com.example.backorder.repository.ProductRepository;
import com.example.backorder.service.BackorderService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Integration tests for the allocation logic.
 * RabbitMQ is mocked — we call BackorderWorkerConsumer.consume() directly,
 * simulating what would happen when a message arrives from the broker.
 */
@SpringBootTest
@TestPropertySource(properties = {
    "app.inventory.sync-cron=0 0 3 31 2 *",        // never fires in tests
    "spring.rabbitmq.host=localhost",
    "spring.autoconfigure.exclude=" +
        "org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration"
})
class BackorderAllocationJobTest {

    @Autowired ProductRepository productRepository;
    @Autowired OrderRepository orderRepository;
    @Autowired BackorderEntryRepository backorderEntryRepository;
    @Autowired BackorderService backorderService;
    @Autowired BackorderWorkerConsumer workerConsumer;

    // Mock the RabbitMQ channel so ACK/NACK calls don't fail in tests
    private final Channel mockChannel = mock(Channel.class);

    private Product product;

    @BeforeEach
    void setup() {
        backorderEntryRepository.deleteAll();
        orderRepository.deleteAll();
        productRepository.deleteAll();

        product = productRepository.save(Product.builder()
                .sku("TEST-001")
                .name("Test Product")
                .availableStock(0)
                .allowsPartialFulfillment(false)
                .defaultStrategy(FulfillmentStrategyType.FIFO)
                .build());
    }

    @Test
    void fifo_fullyFulfillsOrdersInOrder_whenEnoughStock() throws IOException {
        Order o1 = backorderService.placeOrder("customer-1", product.getId(), 3, null, 0, false);
        Order o2 = backorderService.placeOrder("customer-2", product.getId(), 3, null, 0, false);
        Order o3 = backorderService.placeOrder("customer-3", product.getId(), 3, null, 0, false);

        assertThat(o1.getStatus()).isEqualTo(OrderStatus.BACKORDERED);

        // Restock and trigger consumer directly (simulates RabbitMQ delivery)
        product.setAvailableStock(9);
        productRepository.save(product);
        triggerConsumer(product.getId(), 0, 9);

        assertOrderStatus(o1.getId(), OrderStatus.FULFILLED);
        assertOrderStatus(o2.getId(), OrderStatus.FULFILLED);
        assertOrderStatus(o3.getId(), OrderStatus.FULFILLED);
        assertThat(productRepository.findById(product.getId()).orElseThrow().getAvailableStock()).isEqualTo(0);
    }

    @Test
    void fifo_stopsAtFirstUnserviceableOrder_whenInsufficientStock() throws IOException {
        Order o1 = backorderService.placeOrder("customer-1", product.getId(), 5, null, 0, false);
        Order o2 = backorderService.placeOrder("customer-2", product.getId(), 3, null, 0, false);

        product.setAvailableStock(4);
        productRepository.save(product);
        triggerConsumer(product.getId(), 0, 4);

        // 4 units can't cover o1 (needs 5) — stops, doesn't skip to o2
        assertOrderStatus(o1.getId(), OrderStatus.BACKORDERED);
        assertOrderStatus(o2.getId(), OrderStatus.BACKORDERED);
        assertThat(productRepository.findById(product.getId()).orElseThrow().getAvailableStock()).isEqualTo(4);
    }

    @Test
    void priority_servesHigherPriorityFirst() throws IOException {
        Product vipProduct = productRepository.save(Product.builder()
                .sku("VIP-001").name("VIP Item").availableStock(0)
                .allowsPartialFulfillment(false)
                .defaultStrategy(FulfillmentStrategyType.PRIORITY).build());

        Order standard = backorderService.placeOrder("customer-standard", vipProduct.getId(),
                3, FulfillmentStrategyType.PRIORITY, 0, false);
        Order vip = backorderService.placeOrder("customer-vip", vipProduct.getId(),
                3, FulfillmentStrategyType.PRIORITY, 100, false);

        vipProduct.setAvailableStock(3);
        productRepository.save(vipProduct);
        triggerConsumer(vipProduct.getId(), 0, 3);

        assertOrderStatus(vip.getId(), OrderStatus.FULFILLED);
        assertOrderStatus(standard.getId(), OrderStatus.BACKORDERED);
    }

    @Test
    void cancelOrder_releasesBackorderEntry() {
        Order order = backorderService.placeOrder("customer-1", product.getId(), 5, null, 0, false);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.BACKORDERED);

        backorderService.cancelOrder(order.getId());

        Order cancelled = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(cancelled.getStatus()).isEqualTo(OrderStatus.CANCELLED);

        List<BackorderEntry> entries = backorderEntryRepository.findByOrderId(order.getId());
        assertThat(entries).allMatch(e -> e.getStatus() == BackorderStatus.CANCELLED);
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private void triggerConsumer(Long productId, int previousStock, int newStock) throws IOException {
        InventoryRestockedMessage msg = new InventoryRestockedMessage(
                productId, previousStock, newStock, Instant.now(), 0);
        workerConsumer.consume(msg, mockChannel, 1L);
    }

    private void assertOrderStatus(Long orderId, OrderStatus expected) {
        Order o = orderRepository.findById(orderId).orElseThrow();
        assertThat(o.getStatus())
                .as("Order %d should be %s", orderId, expected)
                .isEqualTo(expected);
    }
}
