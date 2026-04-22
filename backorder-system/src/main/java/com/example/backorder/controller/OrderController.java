package com.example.backorder.controller;

import com.example.backorder.config.PerCustomerRateLimiter;
import com.example.backorder.controller.Dtos.PlaceOrderRequest;
import com.example.backorder.model.BackorderEntry;
import com.example.backorder.model.Order;
import com.example.backorder.service.BackorderService;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/orders")
@RequiredArgsConstructor
@Slf4j
public class OrderController {

    private final BackorderService backorderService;
    private final PerCustomerRateLimiter perCustomerRateLimiter;

    /**
     * Place an order. If stock is available, it's fulfilled immediately.
     * If not, it enters the backorder queue with the specified strategy.
     *
     * Rate limiting (two layers):
     *  1. Global:       200 orders/sec across all customers  — @RateLimiter annotation
     *  2. Per-customer: 10 orders/min per customerId         — PerCustomerRateLimiter
     *
     * Both return 429 Too Many Requests with a Retry-After header.
     */
    @PostMapping
    @RateLimiter(name = "orderPlacement", fallbackMethod = "orderPlacementFallback")
    public ResponseEntity<Order> placeOrder(@Valid @RequestBody PlaceOrderRequest request) {
        if (!perCustomerRateLimiter.tryAcquire(request.getCustomerId())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", "60")
                    .header("X-RateLimit-Scope", "per-customer")
                    .build();
        }

        Order order = backorderService.placeOrder(
                request.getCustomerId(),
                request.getProductId(),
                request.getQuantity(),
                request.getStrategy(),
                request.getPriorityScore(),
                request.isAllowsPartialFulfillment()
        );
        return ResponseEntity.ok(order);
    }

    /** Cancel an order and release its backorder entries. */
    @DeleteMapping("/{orderId}")
    public ResponseEntity<Map<String, String>> cancelOrder(@PathVariable Long orderId) {
        backorderService.cancelOrder(orderId);
        return ResponseEntity.ok(Map.of("status", "cancelled", "orderId", orderId.toString()));
    }

    /** Get all backorder entries for an order. */
    @GetMapping("/{orderId}/backorders")
    public ResponseEntity<List<BackorderEntry>> getBackordersForOrder(@PathVariable Long orderId) {
        return ResponseEntity.ok(backorderService.getEntriesForOrder(orderId));
    }

    // ── Fallback ──────────────────────────────────────────────────────────────

    /** Invoked by Resilience4j when the global orderPlacement rate limit is exceeded. */
    private ResponseEntity<Order> orderPlacementFallback(PlaceOrderRequest request, RequestNotPermitted ex) {
        log.warn("[RateLimit] Global order rate limit exceeded for customerId={}", request.getCustomerId());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "1")
                .header("X-RateLimit-Scope", "global")
                .build();
    }
}
