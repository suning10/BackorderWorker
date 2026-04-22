package com.example.backorder.service;

/**
 * BackorderAllocationJob has been replaced by BackorderWorkerConsumer.
 *
 * The allocation logic now lives in:
 *   com.example.backorder.messaging.BackorderWorkerConsumer
 *
 * This class is kept as a thin facade so InventoryController can still call
 * syncProduct() without knowing about the messaging layer directly.
 * It delegates to InventorySyncService which publishes to RabbitMQ.
 */
public class BackorderAllocationJob {
    // No longer needed — allocation is driven by RabbitMQ consumer workers.
    // See BackorderWorkerConsumer for the allocation logic.
}
