package com.example.backorder.messaging;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Message payload published to RabbitMQ when a restock is detected.
 * Serialized as JSON. Must be a plain POJO (no-arg constructor required by Jackson).
 *
 * Replaces the in-process InventoryRestockedEvent — same data, now durable.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class InventoryRestockedMessage {

    private Long productId;
    private int previousStock;
    private int newStock;
    private Instant detectedAt;

    /** Retry attempt count — incremented by the consumer before re-publishing on failure. */
    private int attemptCount;
}
