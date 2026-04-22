# Shipping Documentation

This document covers the end-to-end shipping flow from the moment an order is placed to the point a shipping label is generated. It includes rate shopping mechanics, reliability behaviour, API reference, and integration guidance.

---

## Table of Contents

1. [System Overview](#1-system-overview)
2. [End-to-End Flow](#2-end-to-end-flow)
   - 2.1 [Order Placement](#21-order-placement)
   - 2.2 [Immediate Fulfillment Path](#22-immediate-fulfillment-path)
   - 2.3 [Backorder Path](#23-backorder-path)
   - 2.4 [Rate Shopping](#24-rate-shopping)
   - 2.5 [Carrier Selection](#25-carrier-selection)
   - 2.6 [Label Generation](#26-label-generation)
3. [Order & Shipping States](#3-order--shipping-states)
4. [Rate Shopping Deep Dive](#4-rate-shopping-deep-dive)
   - 4.1 [Parallel Fan-Out](#41-parallel-fan-out)
   - 4.2 [Rate Cache](#42-rate-cache)
   - 4.3 [Circuit Breakers](#43-circuit-breakers)
   - 4.4 [Aggregation & Selection](#44-aggregation--selection)
5. [Async Processing (70K+ packages/day)](#5-async-processing-70k-packagesDay)
6. [API Reference](#6-api-reference)
7. [Data Models](#7-data-models)
8. [Configuration Reference](#8-configuration-reference)
9. [Reliability & Failure Modes](#9-reliability--failure-modes)
10. [Integration Checklist](#10-integration-checklist)

---

## 1. System Overview

The shipping system sits downstream of order fulfillment. Once an order is confirmed as ready to ship (either immediately at placement or after backorder stock is allocated), the shipping layer:

1. Queries FedEx, UPS, and USPS in parallel for rates on the same shipment
2. Selects the cheapest carrier that meets the requested delivery date
3. (Pending integration) Calls the winning carrier's label API and returns a tracking number and label PDF

The two entry paths into shipping — immediate fulfillment and post-backorder allocation — are described in sections 2.2 and 2.3 respectively.

```
Customer
   │
   │  POST /api/orders
   ▼
Order Placement
   │
   ├─── Stock available? ──yes──→ FULFILLED ──────────────────┐
   │                                                          │
   └─── Stock unavailable? ──→ BACKORDERED                   │
              │                      │                        │
              │          Stock restocked (hourly sync         │
              │          or manual restock API)               │
              │                      │                        │
              │          RabbitMQ worker allocates            │
              │                      │                        │
              └──────────────────────┘                        │
                         │                                    │
                    FULFILLED ──────────────────────────────--┘
                                                              │
                                                              ▼
                                                    Rate Shopping
                                                    (FedEx + UPS + USPS in parallel)
                                                              │
                                                    Select cheapest qualifying rate
                                                              │
                                                    Generate shipping label
                                                              │
                                                    Notify customer (tracking number)
```

---

## 2. End-to-End Flow

### 2.1 Order Placement

**Endpoint:** `POST /api/orders`

**Request:**
```json
{
  "customerId": "cust-001",
  "productId": 1,
  "quantity": 2,
  "strategy": "FIFO",
  "priorityScore": 0,
  "allowsPartialFulfillment": false
}
```

The `BackorderService.placeOrder()` method acquires a **pessimistic write lock** on the product row (`SELECT FOR UPDATE`) before checking stock. This ensures two concurrent orders for the same product do not both see sufficient stock.

The order is created with status `PENDING` and immediately transitions to either `FULFILLED` or `BACKORDERED` within the same database transaction.

---

### 2.2 Immediate Fulfillment Path

When `product.availableStock >= quantity`:

```
placeOrder()
    │
    ├─ Deduct stock from product
    ├─ Set order status → FULFILLED
    └─ Save order
         │
         ▼
    [Trigger shipping rate request]    ← integration point, see Section 2.4
         │
         ▼
    Select cheapest carrier
         │
         ▼
    Generate label                     ← integration point, see Section 2.6
         │
         ▼
    Notify customer (tracking number)
```

**Latency target:** Rate shopping adds ~300ms on a cache miss, <1ms on a cache hit. Label generation depends on the carrier API (typically 500ms–2s).

---

### 2.3 Backorder Path

When `product.availableStock < quantity`, the order enters the backorder queue and does not ship until stock is allocated by a RabbitMQ worker.

```
placeOrder()
    │
    ├─ Create BackorderEntry (status=WAITING)
    ├─ Set order status → BACKORDERED
    └─ Notify customer: "item is backordered"
         │
         │  [Stock arrives — hourly InventorySyncService or manual POST /api/inventory/restock]
         │
         ▼
    InventoryEventPublisher
    publishes InventoryRestockedMessage to RabbitMQ
         │
         ▼
    BackorderWorkerConsumer (1–10 auto-scaled workers)
         │
         ├─ Acquire pessimistic lock on product
         ├─ Load backorder queue for the product (sorted by strategy)
         ├─ Run FulfillmentStrategy (FIFO / PRIORITY / PARTIAL)
         ├─ Update BackorderEntry status → ALLOCATED or PARTIALLY_FULFILLED
         ├─ Deduct allocated quantity from product stock
         ├─ Update Order status → FULFILLED or PARTIALLY_FULFILLED
         └─ Notify customer: "item is on its way"
              │
              ▼
         [Trigger shipping rate request]    ← same path as Section 2.4 onwards
```

**Fulfillment strategies affect which orders ship first when stock is limited:**

| Strategy | Behaviour | Use case |
|----------|-----------|----------|
| `FIFO` | Strict queue order; stops at first order it cannot fully satisfy | Fair queue processing |
| `PRIORITY` | Skips unfulfillable orders; serves highest `priorityScore` first | VIP / flash-sale tiers |
| `PARTIAL` | Distributes available stock across all waiting orders proportionally | B2B partial shipment acceptance |

---

### 2.4 Rate Shopping

Once an order is ready to ship (status `FULFILLED` or `PARTIALLY_FULFILLED`), the system needs a shipping rate. This is triggered by calling `ShippingRateService.getRates()` with a `ShipmentRequest`.

**Synchronous path** (for real-time rate display or low-volume use):
```
POST /api/shipping/rates
    │
    ▼
ShippingRateController.getRates()
    │
    ▼
ShippingRateService.getRates()
    │
    ├─── Cache hit? ──yes──→ return cached response (<1ms)
    │
    no
    │
    ├─ Submit CompletableFuture per carrier on carrierRateExecutor thread pool
    │    ├─ FedExRateClient.getRates()   ─┐
    │    ├─ UpsRateClient.getRates()      ├─ run in parallel
    │    └─ UspsRateClient.getRates()    ─┘
    │
    ├─ Wait up to 500ms (aggregation-timeout-ms) for all carriers
    │    If a carrier times out → partialResult=true, continue with others
    │
    ├─ Collect completed rates (empty list from timed-out or CB-open carriers)
    │
    ├─ RateAggregator:
    │    ├─ Mark each rate: meetsDeadline = (estimatedDelivery <= requestedDeliveryDate)
    │    ├─ Sort all rates by price ascending
    │    └─ cheapest = first rate where meetsDeadline=true
    │
    ├─ Cache result (only if no partial result)
    │
    └─ Return ShippingRateResponse
```

**Async path** (for bulk processing of 70K+ packages/day):
```
POST /api/shipping/rates/async
    │
    ├─ Generate correlationId (UUID)
    ├─ Publish ShippingRateRequestMessage to shipping.rate.request.queue
    └─ Return 202 Accepted { "correlationId": "...", "status": "QUEUED" }

        [ShippingRateRequestConsumer — 5–20 auto-scaled workers]
            │
            ├─ Call ShippingRateService.getRates() (same logic as sync path)
            ├─ Log cheapest rate
            └─ TODO: persist result / update order / call label API
                     (see Section 10 — Integration Checklist)
```

---

### 2.5 Carrier Selection

The `RateAggregator` selects from the collected rates using these rules in order:

1. **Filter by deadline** — keep only rates where `estimatedDelivery <= requestedDeliveryDate`. If `requestedDeliveryDate` is null, all rates are eligible.
2. **Sort by price ascending** — cheapest first across all carriers and service levels.
3. **Pick first** — the first element after filtering and sorting is `cheapest`.

If no rate meets the deadline, `cheapest` is `null` in the response. The caller must decide whether to ship anyway at the next-cheapest rate, hold the shipment, or notify the customer.

**Example response:**
```json
{
  "cheapest": {
    "carrier": "UPS",
    "serviceName": "UPS_GROUND",
    "price": 7.99,
    "currency": "USD",
    "estimatedDelivery": "2026-04-26",
    "transitDays": 5,
    "meetsDeadline": true
  },
  "allRates": [
    { "carrier": "UPS",   "serviceName": "UPS_GROUND",              "price": 7.99,  "transitDays": 5 },
    { "carrier": "USPS",  "serviceName": "USPS_GROUND_ADVANTAGE",   "price": 6.79,  "transitDays": 5 },
    { "carrier": "FEDEX", "serviceName": "FEDEX_GROUND",            "price": 8.49,  "transitDays": 5 },
    { "carrier": "USPS",  "serviceName": "USPS_PRIORITY_MAIL",      "price": 11.20, "transitDays": 3 },
    { "carrier": "UPS",   "serviceName": "UPS_3_DAY_SELECT",        "price": 17.50, "transitDays": 3 },
    { "carrier": "FEDEX", "serviceName": "FEDEX_EXPRESS_SAVER",     "price": 19.99, "transitDays": 3 },
    { "carrier": "USPS",  "serviceName": "USPS_PRIORITY_EXPRESS",   "price": 37.90, "transitDays": 1 },
    { "carrier": "UPS",   "serviceName": "UPS_NEXT_DAY_AIR",        "price": 49.99, "transitDays": 1 },
    { "carrier": "FEDEX", "serviceName": "FEDEX_PRIORITY_OVERNIGHT","price": 54.99, "transitDays": 1 }
  ],
  "partialResult": false,
  "fromCache": false,
  "processingMs": 312,
  "queriedAt": "2026-04-21T10:00:00Z"
}
```

> **Note:** `allRates` is sorted by price ascending. Use this list to display a rate-selection UI to the customer or warehouse operator.

---

### 2.6 Label Generation

Label generation is the next step after a carrier is selected. The winning carrier's shipment API is called to:

1. Create a shipment record in the carrier's system
2. Receive a tracking number
3. Receive a label PDF (or ZPL string for thermal printers)

**This step is not yet implemented.** The three carrier endpoints to integrate are:

| Carrier | API | Endpoint |
|---------|-----|----------|
| FedEx | Ship API v1 | `POST /ship/v1/shipments` |
| UPS | Shipping API v1 | `POST /api/shipments/v1/ship` |
| USPS | Label API v3 | `POST /shipments/v3/labels` |

**Where to add the integration:**

In `ShippingRateRequestConsumer.java`, after the rate is selected:

```java
// After: ShippingRateResponse response = shippingRateService.getRates(message.getRequest());
// Add:
CarrierRate winner = response.getCheapest();
if (winner != null) {
    LabelResult label = labelService.generateLabel(message.getRequest(), winner);
    // label.getTrackingNumber()
    // label.getLabelPdf()        ← store in S3 / file storage
    // Update order with trackingNumber
    // Notify customer
}
```

The same `RestClient` beans used for rate fetching (`fedexRestClient`, `upsRestClient`, `uspsRestClient`) can be reused for label calls — they share the same base URL and credentials.

---

## 3. Order & Shipping States

### Order lifecycle

```
PENDING
   │
   ├──── Stock available ────────────────────→ FULFILLED
   │                                               │
   └──── Stock unavailable ──→ BACKORDERED         │
              │                     │              │
              │      Allocation     │              │
              │      (partial) ─────────→ PARTIALLY_FULFILLED
              │      (full)    ─────────→ FULFILLED
              │                                    │
              └──── Cancelled ──→ CANCELLED        │
                                                   ▼
                                              [Rate shop]
                                              [Label generation]
                                              [Notify customer]
```

### BackorderEntry lifecycle

```
WAITING
   │
   ├──── Full allocation ────→ ALLOCATED
   ├──── Partial allocation ─→ PARTIALLY_FULFILLED
   └──── Order cancelled ────→ CANCELLED
```

### Shipping trigger points

Shipping rate shopping should be triggered when an order transitions **into** `FULFILLED` or `PARTIALLY_FULFILLED`. There are two places this happens:

1. **`BackorderService.placeOrder()`** — when stock is sufficient at order time
2. **`BackorderWorkerConsumer.updateOrderStatus()`** — when a backorder allocation completes

Both locations currently notify the customer via `NotificationService`. The shipping rate request should be co-located with those notification calls.

---

## 4. Rate Shopping Deep Dive

### 4.1 Parallel Fan-Out

All carriers are queried simultaneously using `CompletableFuture.supplyAsync()` on a dedicated `carrierRateExecutor` thread pool. Sequential calls would cost 900ms+ (3 × 300ms average latency per carrier); parallel calls reduce this to ~300ms.

```
t=0ms    ─── FedEx request starts ───────────────→ response at ~280ms
t=0ms    ─── UPS request starts ─────────────────→ response at ~310ms
t=0ms    ─── USPS request starts ────────────────→ response at ~250ms
                                                         │
t=500ms  ─── aggregation timeout (if no carrier responds within 500ms)
                                                         │
t=310ms  ─── allOf completes (all three responded before timeout)
                                                         │
                                               Aggregate & return
```

**Thread pool** (`carrierRateExecutor`):
- Core: 20 threads, Max: 50 threads, Queue: 500
- Sized for peak load: 10 requests/sec × 3 carriers = 30 concurrent HTTP calls at 300ms latency ≈ 9–12 active threads

### 4.2 Rate Cache

Repeated route + weight + service combinations are served from an in-process Caffeine cache without any carrier API call.

**Cache key normalization** (`CacheKeyBuilder`):

| Field | Input | Normalized | Reason |
|-------|-------|------------|--------|
| Origin | Full address | 5-digit ZIP only | Carrier rates are zone-based; street address is irrelevant |
| Destination | Full address | 5-digit ZIP only | Same reason |
| Weight | 12.3 oz | Rounded up to nearest 8 oz band → 16 oz | Carrier rate breaks are at half-pound intervals; never underquotes |
| Dimensions | 10.2 × 7.8 × 3.1 in | Ceiling to integers, sorted descending → `11x8x4` | Commutative DIM weight; eliminates orientation variants |
| Deadline | `LocalDate` | `"2026-04-25"` (ISO-8601) | No time component needed |
| Service | `null` | `"ANY"` | Null and any-service map to the same lookup |

**Key format:** `v1:{fromZip}:{toZip}:{weightOz}:{dims}:{deadline}:{service}`

**Example:** `v1:94105:10001:16:11x8x4:2026-04-25:ANY`

**Cache settings:**
- TTL: 60 minutes (rates are stable within a business day)
- Max size: 50,000 entries (~150 MB heap at ~3 KB/entry)
- Expected hit rate: >70% after the first hour of business-hours warmup at 70K packages/day

**When results are not cached:**
- `partialResult=true` — at least one carrier timed out or had its circuit breaker open. Caching an incomplete result would give future callers a false "cheapest" that ignores the missing carrier.

### 4.3 Circuit Breakers

Each carrier has an independent Resilience4j circuit breaker. If a carrier's API becomes unreliable, its breaker opens and that carrier is excluded from rate responses — the other two carriers continue to serve rates.

**Configuration (per carrier, e.g. `FEDEX`):**

| Parameter | Value | Meaning |
|-----------|-------|---------|
| `slidingWindowSize` | 10 | Evaluate the last 10 calls |
| `failureRateThreshold` | 50% | Open breaker if 5/10 calls fail |
| `waitDurationInOpenState` | 30s | Stay open for 30s before trying again |
| `permittedCallsInHalfOpenState` | 3 | Allow 3 probe calls in half-open state |

**What counts as a failure:** Any exception thrown by the carrier client (HTTP 4xx/5xx, timeout, connection refused).

**Effect on response:** When a breaker is open, the carrier's `CompletableFuture` returns an empty list immediately (no blocking). The response includes `"partialResult": true` to signal to the caller that the cheapest rate may not be globally cheapest.

### 4.4 Aggregation & Selection

`RateAggregator.aggregate()` is a pure function (no HTTP calls, no Spring beans) that:

1. Marks each rate with `meetsDeadline = (estimatedDelivery <= requestedDeliveryDate)`
2. Sorts all rates by `price` ascending (cheapest first across all carriers and service levels)
3. Sets `cheapest` to the first rate in the sorted list where `meetsDeadline=true`
4. If `requestedDeliveryDate` is null, sets `cheapest` to the globally cheapest rate

The `allRates` list in the response contains every service level from every carrier, sorted by price. This is the input for a rate-selection UI if you want to let the customer or warehouse operator override the automatic choice.

---

## 5. Async Processing (70K+ packages/day)

For bulk shipment processing, use the async endpoint to avoid blocking the calling thread during carrier HTTP calls.

### Flow

```
Your batch job or order processor
    │
    │  POST /api/shipping/rates/async
    │  Body: { fromAddress, toAddress, packages, requestedDeliveryDate }
    ▼
ShippingRateController
    ├─ Generate correlationId (UUID)
    ├─ Publish ShippingRateRequestMessage to shipping.rate.request.queue
    └─ Return 202 { "correlationId": "abc-123", "status": "QUEUED" }

                    [decoupled — caller returns immediately]

    shipping.rate.request.queue (RabbitMQ, durable)
        │
        │  ShippingRateRequestConsumer (5–20 auto-scaled workers)
        ▼
    ShippingRateService.getRates()  (same parallel fan-out + cache logic)
        │
        ▼
    Log cheapest rate
    TODO: persist / update order / call label API
        │
        ▼
    channel.basicAck()  ← message removed from queue
```

### Queue properties

| Property | Value | Reason |
|----------|-------|--------|
| Queue type | Durable | Survives broker restart; in-flight shipments are not lost |
| Message TTL | 5 minutes | A queued rate request older than 5 min is for a shipment that has already been handled; processing stale prices is worse than discarding them |
| On expiry | Routes to `shipping.rate.dlq` | Ops visibility; do not auto-retry expired messages |
| Worker concurrency | 5–20 | 5 always-on; scales to 20 on queue depth increase |
| Prefetch | 3 | Each message triggers 3 HTTP calls; low prefetch prevents one worker holding too many in-flight messages during a carrier latency spike |

### Throughput calculation

| Metric | Value |
|--------|-------|
| Daily volume | 70,000 packages |
| Average rate (8-hour day) | ~2.4 packages/sec |
| Peak rate (2-hour burst) | ~10 packages/sec |
| Cache hit rate (after warmup) | ~70% |
| Carrier API calls/day (with cache) | ~63,000 (vs 210,000 without cache) |
| Workers needed at peak (cache miss, 300ms/call) | 10 req/s × 0.3s = 3 active threads |

5 always-on workers with prefetch=3 handle peak load with headroom to spare. The max of 20 workers absorbs any unexpected burst.

### Correlating results

The `correlationId` returned from the async endpoint is included in the `ShippingRateRequestMessage`. Pass it through to your label record and order update so you can correlate the rate result back to the originating order.

---

## 6. API Reference

### POST /api/shipping/rates

Synchronous rate quote. Returns cheapest carrier within ~300ms.

**Request body:**
```json
{
  "fromAddress": {
    "zip": "94105",
    "country": "US"
  },
  "toAddress": {
    "zip": "10001",
    "state": "NY",
    "country": "US"
  },
  "packages": [
    {
      "weightOz": 16.0,
      "lengthIn": 12.0,
      "widthIn": 9.0,
      "heightIn": 4.0
    }
  ],
  "requestedDeliveryDate": "2026-04-26",
  "servicePreference": null
}
```

| Field | Type | Required | Notes |
|-------|------|----------|-------|
| `fromAddress.zip` | String | Yes | 5-digit US ZIP |
| `toAddress.zip` | String | Yes | 5-digit US ZIP |
| `packages[].weightOz` | double | Yes | Weight in ounces |
| `packages[].lengthIn` | double | Yes | Length in inches |
| `packages[].widthIn` | double | Yes | Width in inches |
| `packages[].heightIn` | double | Yes | Height in inches |
| `requestedDeliveryDate` | LocalDate | No | ISO-8601 date. Null = any delivery date |
| `servicePreference` | String | No | `"GROUND"`, `"EXPRESS"`, `"OVERNIGHT"`. Null = all service levels considered |

**Response:** `200 OK` with `ShippingRateResponse` (see [Section 2.5](#25-carrier-selection) for example)

---

### POST /api/shipping/rates/async

Async rate quote for bulk processing. Returns immediately.

**Request body:** Same as `POST /api/shipping/rates`

**Response:** `202 Accepted`
```json
{
  "correlationId": "550e8400-e29b-41d4-a716-446655440000",
  "status": "QUEUED"
}
```

---

### POST /api/orders

Places an order. Immediately fulfills if stock is available; otherwise backordered.

**Request body:**
```json
{
  "customerId": "cust-001",
  "productId": 1,
  "quantity": 2,
  "strategy": "FIFO",
  "priorityScore": 0,
  "allowsPartialFulfillment": false
}
```

| Field | Type | Required | Notes |
|-------|------|----------|-------|
| `customerId` | String | Yes | |
| `productId` | Long | Yes | |
| `quantity` | int | Yes | Minimum 1 |
| `strategy` | Enum | No | `FIFO`, `PRIORITY`, `PARTIAL`. Defaults to product's `defaultStrategy` |
| `priorityScore` | int | No | 0 = standard. Positive = elevated. Only meaningful with `PRIORITY` strategy |
| `allowsPartialFulfillment` | boolean | No | Default false. If true, order can be shipped in multiple shipments |

**Response:** `200 OK` with the created `Order` object

---

### POST /api/inventory/restock

Manually restock a product. Triggers backorder allocation via RabbitMQ.

**Request body:**
```json
{
  "productId": 1,
  "newStock": 100
}
```

---

### GET /api/backorders/queue/{productId}

Returns the current backorder queue for a product, sorted by the product's default strategy.

---

## 7. Data Models

### Order

| Field | Type | Description |
|-------|------|-------------|
| `id` | Long | Auto-generated primary key |
| `customerId` | String | Caller-supplied customer identifier |
| `status` | Enum | `PENDING`, `BACKORDERED`, `PARTIALLY_FULFILLED`, `FULFILLED`, `CANCELLED` |
| `createdAt` | Instant | Set on first persist |
| `updatedAt` | Instant | Updated on every status change |

### Product

| Field | Type | Description |
|-------|------|-------------|
| `id` | Long | Auto-generated primary key |
| `sku` | String | Unique product identifier |
| `availableStock` | int | Unreserved units in warehouse |
| `allowsPartialFulfillment` | boolean | Whether partial shipments are acceptable |
| `defaultStrategy` | Enum | `FIFO`, `PRIORITY`, `PARTIAL` |
| `lastSyncedAt` | Instant | Timestamp of last inventory sync |

### BackorderEntry

| Field | Type | Description |
|-------|------|-------------|
| `id` | Long | Auto-generated primary key |
| `orderId` | Long | Foreign key to Order |
| `productId` | Long | Foreign key to Product |
| `quantityRequested` | int | Original requested quantity |
| `quantityFulfilled` | int | Units allocated so far (incremented on each allocation) |
| `priorityScore` | int | 0 = standard; positive = elevated priority |
| `fulfillmentStrategy` | Enum | Per-entry strategy override |
| `allowsPartialFulfillment` | boolean | |
| `status` | Enum | `WAITING`, `ALLOCATED`, `PARTIALLY_FULFILLED`, `CANCELLED` |

### ShipmentRequest

| Field | Type | Description |
|-------|------|-------------|
| `fromAddress` | Address | Sender ZIP, state, country |
| `toAddress` | Address | Recipient ZIP, state, country |
| `packages` | List | Each package: weightOz, lengthIn, widthIn, heightIn |
| `requestedDeliveryDate` | LocalDate | Latest acceptable delivery. Null = no constraint |
| `servicePreference` | String | Optional service-level filter |

### CarrierRate

| Field | Type | Description |
|-------|------|-------------|
| `carrier` | Enum | `FEDEX`, `UPS`, `USPS` |
| `serviceName` | String | Carrier-specific service code |
| `price` | BigDecimal | Quoted rate in USD |
| `estimatedDelivery` | LocalDate | Carrier-estimated delivery date |
| `transitDays` | int | Business days in transit |
| `meetsDeadline` | boolean | True if `estimatedDelivery <= requestedDeliveryDate` |

---

## 8. Configuration Reference

All shipping settings live under the `shipping:` prefix in `application.yml`. Override via environment variables in production.

### Carrier credentials

```yaml
shipping:
  fedex:
    base-url: https://apis.fedex.com
    client-id: ${FEDEX_CLIENT_ID}
    client-secret: ${FEDEX_CLIENT_SECRET}
    account-number: ${FEDEX_ACCOUNT}
    connect-timeout-ms: 3000
    read-timeout-ms: 5000
  ups:
    base-url: https://onlinetools.ups.com
    client-id: ${UPS_CLIENT_ID}
    client-secret: ${UPS_CLIENT_SECRET}
  usps:
    base-url: https://api.usps.com
    client-id: ${USPS_CLIENT_ID}
    client-secret: ${USPS_CLIENT_SECRET}
```

### Performance tuning

```yaml
shipping:
  aggregation-timeout-ms: 500   # Max wait for all carriers. Raise if carrier p99 > 400ms.
                                 # Lower if you need sub-300ms p99 and can accept more partial results.
  cache:
    ttl-minutes: 60              # Raise for more hits; lower for fresher rates (e.g. fuel surcharge days)
    max-size: 50000              # Reduce if heap is constrained. 10K covers most single-warehouse scenarios.
  executor:
    core-pool-size: 20           # Handles 2× steady-state peak without queuing
    max-pool-size: 50            # Absorbs 5× burst
    queue-capacity: 500
  rabbitmq:
    min-workers: 5
    max-workers: 20
    prefetch: 3
    message-ttl-ms: 300000       # 5 minutes. Reduce if your order processing SLA is tighter.
```

### Circuit breakers

```yaml
resilience4j:
  circuitbreaker:
    instances:
      FEDEX:
        slidingWindowSize: 10
        failureRateThreshold: 50     # Open if 50% of last 10 calls fail
        waitDurationInOpenState: 30s  # Stay open 30s before probing
        permittedNumberOfCallsInHalfOpenState: 3
      UPS:   # same settings
      USPS:  # same settings
```

---

## 9. Reliability & Failure Modes

### Carrier API is down

**Detection:** Circuit breaker opens after 5/10 consecutive failures.

**Behaviour:**
- Carrier is excluded from the rate response
- `partialResult: true` in response
- Result is not cached (to avoid poisoning future callers with a two-carrier-only result)
- Circuit breaker probes again after 30s

**Operator action:** Monitor circuit breaker state via Spring Boot Actuator health endpoint (`/actuator/health`). All three carrier breakers register health indicators when `registerHealthIndicator: true`.

---

### Carrier API is slow

**Detection:** Aggregation timeout fires at 500ms.

**Behaviour:** Same as "carrier is down" — partial result returned with the slow carrier excluded.

**Tuning:** Increase `shipping.aggregation-timeout-ms` if the slow carrier is consistently slightly above 500ms and its rates are important. Decrease it if you need tighter latency SLAs and partial results are acceptable.

---

### RabbitMQ message expires (async path)

**Detection:** Message TTL (5 minutes) fires before a worker picks it up.

**Behaviour:** Message is routed to `shipping.rate.dlq`. The originating order does not receive a rate or label automatically.

**Operator action:**
- Inspect `shipping.rate.dlq` in the RabbitMQ Management UI (http://localhost:15672)
- Re-submit the rate request manually if the shipment is still pending
- Do not replay expired messages automatically — the rates would be stale

---

### Worker fails after picking up a message (async path)

**Behaviour:**
- `ShippingRateRequestConsumer` calls `channel.basicNack(requeue=false)`
- RabbitMQ routes the message to `shipping.rate.dlq` after the container's retry policy exhausts (3 attempts, exponential backoff: 1s → 2s → 4s)

**Operator action:** Inspect `shipping.rate.dlq`. If the failure was transient (carrier timeout, DB connection blip), the message can be re-published to `shipping.rate.request.queue` after the underlying issue is resolved.

---

### Rate cache returns a stale price

Rates are cached for 60 minutes. FedEx and UPS update fuel surcharges weekly, but do not change base rates intra-day. The 60-minute TTL means the worst-case stale window is 60 minutes.

**If real-time accuracy is required** (e.g. for customer-facing billing, not just internal carrier selection):
- Reduce `shipping.cache.ttl-minutes` to 0 to disable caching
- Or add a cache invalidation hook when a carrier announces a rate change

---

## 10. Integration Checklist

The following items are **stubs or TODOs** in the current codebase. Each one must be completed before the system is production-ready.

### Required for shipping to work end-to-end

- [ ] **Set carrier credentials**
  Set environment variables: `FEDEX_CLIENT_ID`, `FEDEX_CLIENT_SECRET`, `FEDEX_ACCOUNT`, `UPS_CLIENT_ID`, `UPS_CLIENT_SECRET`, `USPS_CLIENT_ID`, `USPS_CLIENT_SECRET`.

- [ ] **Replace stub rate implementations**
  In `FedExRateClient`, `UpsRateClient`, and `UspsRateClient`, replace `return stubRates(request)` with the real HTTP call. The `RestClient` bean, request body builder, and response mapper are already scaffolded with `TODO` comments.

- [ ] **Implement label generation**
  Create a `LabelService` that calls the winning carrier's shipment/label API. Wire it into `ShippingRateRequestConsumer` at the `TODO` comment. Store the label PDF in S3 or your file store. Write `trackingNumber` back to the order record.

- [ ] **Trigger rate shopping from order fulfillment**
  In `BackorderService.placeOrder()` and `BackorderWorkerConsumer.updateOrderStatus()`, after the order transitions to `FULFILLED` or `PARTIALLY_FULFILLED`, call `ShippingRateService.getRates()` (sync) or publish to `shipping.rate.request.queue` (async). Today only a notification is sent.

### Required for production reliability

- [ ] **Replace notification stubs**
  `NotificationService` only logs. Replace with SendGrid (email), Twilio (SMS), or your notification provider. Key events to send: `notifyBackordered`, `notifyFulfilled`, `notifyPartiallyFulfilled`, `notifyCancelled`.

- [ ] **Replace `InventorySyncService.fetchUpstreamStock()`**
  Currently returns a random value. Replace with a real ERP or WMS API call.

- [ ] **Replace H2 with a persistent database**
  H2 is in-memory (`create-drop`). Use PostgreSQL or MySQL for production. Add Flyway or Liquibase for schema migrations.

- [ ] **Persist DLQ failures**
  `DeadLetterQueueMonitor` only logs. Write failed messages to a `failed_allocations` table and add alerting (PagerDuty, OpsGenie) so ops are notified of unprocessed shipments.

- [ ] **Add metrics**
  Instrument `ShippingRateService` with Micrometer counters and timers: cache hit rate, per-carrier latency, circuit breaker state, DLQ depth. Expose via Prometheus (`/actuator/prometheus`) and wire into your Grafana dashboard.
