package com.example.backorder.shipping.model;

import lombok.Builder;
import lombok.Data;

import java.time.Instant;
import java.util.List;

@Data
@Builder(toBuilder = true)
public class ShippingRateResponse {

    /** All rates from all available carriers, sorted by price ascending. */
    private List<CarrierRate> allRates;

    /**
     * Cheapest rate that meets the requested delivery deadline.
     * Null if no carrier can meet the deadline, or if requestedDeliveryDate was null
     * (in which case cheapest of allRates is the answer).
     */
    private CarrierRate cheapest;

    /**
     * True when at least one carrier timed out or had a circuit-breaker open.
     * The cheapest may not be globally cheapest if a carrier's rates are missing.
     */
    private boolean partialResult;

    private boolean fromCache;
    private long processingMs;
    private Instant queriedAt;
}
