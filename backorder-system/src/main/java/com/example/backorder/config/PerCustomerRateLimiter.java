package com.example.backorder.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Per-customer order rate limiter.
 *
 * Protects against a single customer overwhelming the order queue (e.g. a runaway
 * integration script, a UI bug that re-submits on every render, or an abuse attempt).
 *
 * Why Caffeine instead of Resilience4j's own registry for per-customer instances?
 *   Resilience4j's in-memory registry has no eviction — storing one RateLimiter per
 *   customer would grow unbounded as new customers place orders. Caffeine's
 *   expireAfterAccess evicts customers who haven't placed an order in the configured
 *   idle window, bounding heap usage even with millions of distinct customer IDs.
 *
 * Defaults (all configurable via application.yml):
 *   - 10 orders per minute per customer
 *   - Evict after 10 minutes of inactivity
 *   - Max 100 000 concurrent customer entries (~50 MB heap estimate)
 */
@Component
@Slf4j
public class PerCustomerRateLimiter {

    private final Cache<String, RateLimiter> limiterCache;
    private final RateLimiterConfig config;

    public PerCustomerRateLimiter(
            @Value("${app.rate-limiter.per-customer-orders-per-minute:10}") int ordersPerMinute,
            @Value("${app.rate-limiter.per-customer-cache-max-size:100000}") long maxSize,
            @Value("${app.rate-limiter.per-customer-idle-eviction-minutes:10}") int idleEvictionMinutes) {

        this.config = RateLimiterConfig.custom()
                .limitForPeriod(ordersPerMinute)
                .limitRefreshPeriod(Duration.ofMinutes(1))
                .timeoutDuration(Duration.ZERO)   // reject immediately — never block caller
                .build();

        this.limiterCache = Caffeine.newBuilder()
                .expireAfterAccess(idleEvictionMinutes, TimeUnit.MINUTES)
                .maximumSize(maxSize)
                .build();
    }

    /**
     * Returns true if the customer is within their rate limit, false if they have exceeded it.
     * A new RateLimiter is created on first access for a customer and reused on subsequent calls.
     */
    public boolean tryAcquire(String customerId) {
        RateLimiter limiter = limiterCache.get(customerId,
                id -> RateLimiter.of("customer-" + id, config));
        boolean permitted = limiter.acquirePermission();
        if (!permitted) {
            log.warn("[RateLimit] Per-customer limit exceeded: customerId={}", customerId);
        }
        return permitted;
    }
}
