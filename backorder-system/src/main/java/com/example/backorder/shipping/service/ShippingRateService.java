package com.example.backorder.shipping.service;

import com.example.backorder.shipping.cache.CacheKeyBuilder;
import com.example.backorder.shipping.cache.ShippingRateCache;
import com.example.backorder.shipping.client.CarrierRateClient;
import com.example.backorder.shipping.model.CarrierRate;
import com.example.backorder.shipping.model.ShipmentRequest;
import com.example.backorder.shipping.model.ShippingRateResponse;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Orchestrates parallel carrier rate fetching with caching and circuit breakers.
 *
 * Hot path for 70K packages/day:
 *
 *   ┌─ cache hit? ──yes──→ return cached response (~0 ms)
 *   │
 *   no
 *   │
 *   └─ fan-out to all carriers in parallel via carrierRateExecutor
 *      → CompletableFuture.allOf with aggregation-timeout-ms cap
 *      → collect completed results (partial results if any carrier timed out / CB open)
 *      → aggregate: mark deadline compliance, sort by price, pick cheapest
 *      → cache if all carriers responded (no partial)
 *      → return
 *
 * Expected p50/p99 latencies:
 *   Cache hit:  < 1 ms
 *   Cache miss: ~200–500 ms (limited by slowest carrier within the timeout)
 */
@Service
@Slf4j
public class ShippingRateService {

    private final List<CarrierRateClient> carrierClients;
    private final ShippingRateCache cache;
    private final CacheKeyBuilder cacheKeyBuilder;
    private final RateAggregator aggregator;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final Executor carrierExecutor;

    @Value("${shipping.aggregation-timeout-ms:500}")
    private long aggregationTimeoutMs;

    public ShippingRateService(
            List<CarrierRateClient> carrierClients,
            ShippingRateCache cache,
            CacheKeyBuilder cacheKeyBuilder,
            RateAggregator aggregator,
            CircuitBreakerRegistry circuitBreakerRegistry,
            @Qualifier("carrierRateExecutor") Executor carrierExecutor) {
        this.carrierClients = carrierClients;
        this.cache = cache;
        this.cacheKeyBuilder = cacheKeyBuilder;
        this.aggregator = aggregator;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.carrierExecutor = carrierExecutor;
    }

    public ShippingRateResponse getRates(ShipmentRequest request) {
        String cacheKey = cacheKeyBuilder.build(request);

        // 1. Cache lookup — avoids all HTTP calls for repeated routes
        Optional<ShippingRateResponse> cached = cache.get(cacheKey);
        if (cached.isPresent()) {
            return cached.get().toBuilder().fromCache(true).build();
        }

        long start = System.currentTimeMillis();

        // 2. Fan out to all carriers in parallel
        List<CompletableFuture<List<CarrierRate>>> futures = carrierClients.stream()
                .map(client -> CompletableFuture.supplyAsync(
                        () -> callWithCircuitBreaker(client, request),
                        carrierExecutor))
                .toList();

        // 3. Wait for all carriers, bounded by the aggregation timeout
        boolean timedOut = false;
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .get(aggregationTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            timedOut = true;
            log.warn("[Shipping] Carrier fan-out timed out after {}ms — returning partial results",
                    aggregationTimeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[Shipping] Interrupted while waiting for carrier responses");
        } catch (Exception e) {
            log.error("[Shipping] Unexpected error during fan-out: {}", e.getMessage());
        }

        // 4. Collect all completed results; incomplete futures contribute nothing
        List<CarrierRate> allRates = new ArrayList<>();
        boolean hasFailure = timedOut;

        for (CompletableFuture<List<CarrierRate>> f : futures) {
            if (f.isDone() && !f.isCompletedExceptionally()) {
                try {
                    allRates.addAll(f.get());
                } catch (Exception e) {
                    hasFailure = true;
                }
            } else if (!f.isDone()) {
                hasFailure = true;
                f.cancel(false); // release the thread; don't wait for straggler
            } else {
                hasFailure = true; // completed exceptionally
            }
        }

        long processingMs = System.currentTimeMillis() - start;
        log.info("[Shipping] Collected {} rates from {} carriers in {}ms (partial={})",
                allRates.size(), carrierClients.size(), processingMs, hasFailure);

        // 5. Aggregate: mark deadlines, sort, pick cheapest
        ShippingRateResponse response = aggregator.aggregate(
                allRates, request.getRequestedDeliveryDate(), hasFailure, processingMs, false);

        // 6. Cache only when all carriers responded — partial results could mislead future callers
        if (!hasFailure) {
            cache.put(cacheKey, response);
        }

        return response;
    }

    /**
     * Wraps a carrier call in its circuit breaker.
     * Returns an empty list (rather than throwing) so the fan-out can continue
     * collecting rates from other carriers.
     */
    private List<CarrierRate> callWithCircuitBreaker(CarrierRateClient client, ShipmentRequest request) {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(client.getCarrierName().name());
        try {
            return cb.executeSupplier(() -> client.getRates(request));
        } catch (CallNotPermittedException e) {
            log.warn("[Shipping] Circuit breaker OPEN for carrier={}", client.getCarrierName());
            return List.of();
        } catch (Exception e) {
            log.error("[Shipping] Carrier={} failed: {}", client.getCarrierName(), e.getMessage());
            return List.of();
        }
    }
}
