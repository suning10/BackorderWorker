# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Run Commands

```bash
# Build the JAR
mvn clean package

# Build without running tests
mvn clean package -DskipTests

# Run locally (requires RabbitMQ running separately)
mvn spring-boot:run

# Run all tests
mvn test

# Run a specific test class
mvn test -Dtest=BackorderAllocationJobTest

# Start all services (RabbitMQ + App) via Docker
docker-compose up --build

# Stop services
docker-compose down
```

**Local access points:**
- App: http://localhost:8080
- RabbitMQ Management UI: http://localhost:15672 (guest/guest)
- H2 Console: http://localhost:8080/h2-console

## Architecture Overview

This is a Spring Boot 3.2 / Java 17 backorder handling system that immediately fulfills orders when stock is available and queues orders for async allocation when stock is insufficient.

### Order Flow

1. `POST /api/orders` → `OrderController` → `BackorderService`
2. If stock available: order is FULFILLED immediately (pessimistic lock on Product row)
3. If insufficient stock: `BackorderEntry` is created (status=WAITING), order becomes BACKORDERED
4. When inventory is restocked (via manual API or hourly sync), `InventoryEventPublisher` sends an `InventoryRestockedMessage` to RabbitMQ
5. `BackorderWorkerConsumer` (auto-scaled 1–10 workers) picks up the message, acquires a pessimistic lock on the product, runs the fulfillment strategy, updates statuses, and ACKs/NACKs the message

### Fulfillment Strategies

Three strategies selectable per product or per backorder entry:
- **FIFO**: Strict queue order; stops at first order it cannot fully satisfy
- **PRIORITY**: Sorts by `priorityScore DESC` then `createdAt ASC`; skips unfulfillable orders
- **PARTIAL**: Spreads available stock across all waiting orders; never skips

`StrategyResolver` maps `FulfillmentStrategyType` enum to the appropriate Spring bean.

### Messaging (RabbitMQ)

- **Exchange**: `backorder.exchange` (DirectExchange), routing key `inventory.restocked`
- **Work queue**: `backorder.work.queue` — durable, manual ACK, prefetch=5
- **Dead-letter**: after 3 failed attempts (exponential backoff: 2s → 30s max) messages route to `backorder.dead.queue`
- `DeadLetterQueueMonitor` logs DLQ messages (hook for alerting/replay)

### Concurrency Safety

- `ProductRepository.findByIdForUpdate()` uses `PESSIMISTIC_WRITE` lock to prevent double-allocation across concurrent workers
- `BackorderWorkerConsumer.consume()` is `@Transactional` — all DB updates commit or rollback atomically
- Manual ACK ensures messages are only removed from the queue on successful commit

### Scheduled Jobs

- **InventorySyncService**: Hourly (`0 0 * * * *`) — syncs stock levels from upstream (stub: replace `fetchUpstreamStock()` with real ERP call); publishes restock events if stock increased
- **StaleBackorderSweepJob**: Daily 9 AM (`0 0 9 * * *`) — notifies customers of backorders older than 7 days

### Stub Implementations to Replace

- `NotificationService` — logs only; wire up real email/SMS (SendGrid, Twilio, etc.)
- `InventorySyncService.fetchUpstreamStock()` — returns random value; replace with real ERP API
- `DeadLetterQueueMonitor` — logs only; add alerting and persistence for failed allocations

### Database

H2 in-memory (`backorderdb`) with `create-drop` DDL. Schema seeded by `DataInitializer` (3 products at 0 stock). For production, replace with MySQL/PostgreSQL and add Flyway/Liquibase migrations.

---

## Shipping Rate Comparison Module

Located in `src/main/java/com/example/backorder/shipping/`. Compares FedEx, UPS, and USPS rates in parallel and returns the cheapest option that meets the requested delivery date. Designed for 70K+ packages/day.

### Key Endpoints

- `POST /api/shipping/rates` — synchronous, waits for all carriers (~300ms), returns cheapest
- `POST /api/shipping/rates/async` — fire-and-forget, queues request via RabbitMQ, returns `correlationId`

### Architecture

```
ShippingRateController
    ↓
ShippingRateService
    ├─ cache hit? → return immediately (~0ms)
    └─ miss → fan-out via CompletableFuture to all CarrierRateClient beans
               (FedExRateClient, UpsRateClient, UspsRateClient)
               each wrapped in Resilience4j CircuitBreaker
               bounded by aggregation-timeout-ms (default 500ms)
               ↓
           RateAggregator → filter by deadline, sort by price, pick cheapest
               ↓
           cache result (if all carriers responded)
```

**Cache** (`ShippingRateCache`): Caffeine, 1-hour TTL, 50K entries. Key built by `CacheKeyBuilder` — normalized to ZIP codes only, weight rounded to 8oz bands, dimensions sorted — maximises hit rate for repeated routes. Cache hit rate should stabilise above 70% after one hour of warmup.

**Circuit breakers**: Resilience4j, one per carrier (`FEDEX`, `UPS`, `USPS`). If a carrier's CB is open, that carrier returns an empty list and `partialResult=true` in the response — the cheapest from remaining carriers is still returned.

**Thread pool** (`carrierRateExecutor`): 20 core / 50 max / 500 queue. Dedicated and isolated from Tomcat threads so carrier latency spikes cannot block the web layer.

**Async queue**: `shipping.rate.request.queue` with 5-minute message TTL (stale rate requests are discarded). Workers auto-scale from 5 to 20. DLQ: `shipping.rate.dlq`.

### Connecting Real Carrier APIs

Each carrier client has a stub `stubRates()` and a commented-out real API call. To wire up:

1. Set env vars: `FEDEX_CLIENT_ID`, `FEDEX_CLIENT_SECRET`, `FEDEX_ACCOUNT`, `UPS_CLIENT_ID`, `UPS_CLIENT_SECRET`, `USPS_CLIENT_ID`, `USPS_CLIENT_SECRET`
2. In each client, replace `return stubRates(request)` with the real HTTP call and response parser
3. For the async result: implement the TODO in `ShippingRateRequestConsumer` to persist/forward the `ShippingRateResponse`
