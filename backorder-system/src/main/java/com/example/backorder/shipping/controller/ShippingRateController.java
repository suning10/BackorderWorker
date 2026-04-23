package com.example.backorder.shipping.controller;

import com.example.backorder.shipping.model.ShipmentRequest;
import com.example.backorder.shipping.model.ShippingRateRequestMessage;
import com.example.backorder.shipping.model.ShippingRateResponse;
import com.example.backorder.shipping.service.ShippingRateService;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * REST API for shipping rate comparison.
 *
 * POST /api/shipping/rates        — synchronous: waits for all carriers, returns cheapest (~300ms)
 * POST /api/shipping/rates/async  — async: queues the request, returns 202 + correlationId
 */
@RestController
@RequestMapping("/api/shipping")
@RequiredArgsConstructor
@Slf4j
public class ShippingRateController {

    private final ShippingRateService shippingRateService;
    private final RabbitTemplate rabbitTemplate;

    @Value("${shipping.rabbitmq.exchange}")
    private String exchange;

    @Value("${shipping.rabbitmq.request-routing-key}")
    private String requestRoutingKey;

    /**
     * Synchronous rate quote.
     *
     * All carriers are queried in parallel; the response includes the cheapest rate
     * that meets the requested delivery date, plus all individual rates for display.
     *
     * Use this endpoint for:
     *  - Interactive UI rate shoppers (customer checks out, wants to see options)
     *  - Low-volume, latency-sensitive integrations
     *
     * Example:
     * POST /api/shipping/rates
     * {
     *   "fromAddress": { "zip": "94105", "country": "US" },
     *   "toAddress":   { "zip": "10001", "country": "US" },
     *   "packages": [{ "weightOz": 12.0, "lengthIn": 10, "widthIn": 8, "heightIn": 4 }],
     *   "requestedDeliveryDate": "2026-04-25"
     * }
     */
    @PostMapping("/rates")
    @RateLimiter(name = "shippingRateSync", fallbackMethod = "syncRateLimitFallback")
    public ResponseEntity<ShippingRateResponse> getRates(@Valid @RequestBody ShipmentRequest request) {
        log.info("[API] Sync rate request: {} → {} deadline={}",
                request.getFromAddress().getZip(),
                request.getToAddress().getZip(),
                request.getRequestedDeliveryDate());

        ShippingRateResponse response = shippingRateService.getRates(request);
        return ResponseEntity.ok(response);
    }

    /**
     * Asynchronous rate quote (fire-and-forget).
     *
     * The request is published to RabbitMQ and processed by a ShippingRateRequestConsumer
     * worker. Returns immediately with a correlationId to track the result.
     *
     * Use this endpoint for:
     *  - Bulk pre-rating of 70 K+ packages/day in a batch job
     *  - Background enrichment of orders (rate at order placement, ship later)
     *
     * The result is currently logged by the consumer. Wire up a result queue listener
     * (see TODO in ShippingRateRequestConsumer) to persist or forward the selected rate.
     */
    @PostMapping("/rates/async")
    @RateLimiter(name = "shippingRateAsync", fallbackMethod = "asyncRateLimitFallback")
    public ResponseEntity<Map<String, String>> getRatesAsync(
            @Valid @RequestBody ShipmentRequest request,
            @RequestParam(required = false) Long orderId) {

        String correlationId = UUID.randomUUID().toString();

        ShippingRateRequestMessage message = new ShippingRateRequestMessage(
                correlationId, request, orderId, Instant.now());

        rabbitTemplate.convertAndSend(exchange, requestRoutingKey, message);

        log.info("[API] Async rate request queued: correlationId={} orderId={} {} → {}",
                correlationId, orderId,
                request.getFromAddress().getZip(),
                request.getToAddress().getZip());

        return ResponseEntity.accepted()
                .body(Map.of("correlationId", correlationId,
                             "status", "QUEUED"));
    }

    // ── Fallbacks ─────────────────────────────────────────────────────────────

    private ResponseEntity<ShippingRateResponse> syncRateLimitFallback(
            ShipmentRequest request, RequestNotPermitted ex) {
        log.warn("[RateLimit] shippingRateSync limit exceeded: {} → {}",
                request.getFromAddress().getZip(), request.getToAddress().getZip());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "1")
                .build();
    }

    private ResponseEntity<Map<String, String>> asyncRateLimitFallback(
            ShipmentRequest request, RequestNotPermitted ex) {
        log.warn("[RateLimit] shippingRateAsync limit exceeded: {} → {}",
                request.getFromAddress().getZip(), request.getToAddress().getZip());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "1")
                .body(Map.of("error", "Too many requests. Retry after 1 second."));
    }
}
