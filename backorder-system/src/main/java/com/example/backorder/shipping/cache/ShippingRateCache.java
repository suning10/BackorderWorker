package com.example.backorder.shipping.cache;

import com.example.backorder.shipping.model.ShippingRateResponse;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * In-process Caffeine cache for carrier rate responses.
 *
 * Why not @Cacheable?
 *   We need explicit control over TTL-per-entry and programmatic stats access.
 *   The wrapper is a thin class — swap the backing store to Redis here if the
 *   app ever scales to many instances and cross-JVM sharing becomes necessary.
 *
 * TTL: 60 minutes (rates are stable within a day; 1h balances freshness vs hit rate)
 * Max size: 50 000 entries (~150 MB heap). Each entry is a route × weight × service combination.
 * At 70 K packages/day to ~5 K ZIP pairs, the cache warms quickly and hit rate stabilises
 * above 70% within the first hour of a business day.
 */
@Component
@Slf4j
public class ShippingRateCache {

    private final Cache<String, ShippingRateResponse> store;

    public ShippingRateCache(
            @Value("${shipping.cache.ttl-minutes:60}") int ttlMinutes,
            @Value("${shipping.cache.max-size:50000}") long maxSize) {

        this.store = Caffeine.newBuilder()
                .expireAfterWrite(ttlMinutes, TimeUnit.MINUTES)
                .maximumSize(maxSize)
                .recordStats()
                .build();
    }

    public Optional<ShippingRateResponse> get(String key) {
        ShippingRateResponse value = store.getIfPresent(key);
        if (value != null) {
            log.debug("[RateCache] HIT  key={}", key);
        } else {
            log.debug("[RateCache] MISS key={}", key);
        }
        return Optional.ofNullable(value);
    }

    public void put(String key, ShippingRateResponse response) {
        store.put(key, response);
    }

    /** Expose Caffeine stats for logging / metrics endpoints. */
    public CacheStats stats() {
        return store.stats();
    }
}
