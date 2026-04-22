package com.example.backorder.service;

import com.example.backorder.messaging.InventoryEventPublisher;
import com.example.backorder.model.Product;
import com.example.backorder.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * Syncs inventory from the upstream source (stub — replace fetchUpstreamStock()
 * with your real ERP/warehouse API call).
 *
 * When stock increases, publishes a durable message to RabbitMQ.
 * BackorderWorkerConsumer picks it up and runs allocation asynchronously.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class InventorySyncService {

    private final ProductRepository productRepository;
    private final InventoryEventPublisher eventPublisher;  // RabbitMQ publisher

    @Scheduled(cron = "${app.inventory.sync-cron}")
    public void scheduledSync() {
        log.info("Hourly inventory sync triggered at {}", Instant.now());
        syncAll();
    }

    public void manualSync() {
        log.info("Manual inventory sync triggered at {}", Instant.now());
        syncAll();
    }

    @Transactional
    public void syncProduct(Long productId) {
        productRepository.findById(productId).ifPresent(product -> {
            log.info("Targeted sync for productId={}", productId);
            syncSingleProduct(product);
        });
    }

    @Transactional
    public void syncAll() {
        List<Product> products = productRepository.findAll();
        log.info("Syncing {} products", products.size());
        products.forEach(this::syncSingleProduct);
    }

    private void syncSingleProduct(Product product) {
        int previousStock = product.getAvailableStock();
        int upstreamStock = fetchUpstreamStock(product.getSku());

        product.setAvailableStock(upstreamStock);
        product.setLastSyncedAt(Instant.now());
        productRepository.save(product);

        if (upstreamStock > previousStock) {
            log.info("Stock increase detected for sku={}: {} -> {}",
                    product.getSku(), previousStock, upstreamStock);
            // Publish durable message — survives app restart between publish and consume
            eventPublisher.publishRestock(product.getId(), previousStock, upstreamStock);
        } else {
            log.debug("No stock increase for sku={} (upstream={}, local={})",
                    product.getSku(), upstreamStock, previousStock);
        }
    }

    /**
     * STUB — replace with your real upstream call.
     * e.g. return warehouseApiClient.getStock(sku);
     */
    private int fetchUpstreamStock(String sku) {
        return productRepository.findBySku(sku)
                .map(Product::getAvailableStock)
                .orElse(0);
    }
}
