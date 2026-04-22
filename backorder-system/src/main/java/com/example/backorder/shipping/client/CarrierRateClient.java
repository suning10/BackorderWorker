package com.example.backorder.shipping.client;

import com.example.backorder.shipping.model.CarrierName;
import com.example.backorder.shipping.model.CarrierRate;
import com.example.backorder.shipping.model.ShipmentRequest;

import java.util.List;

/**
 * Contract for a carrier-specific rate client.
 *
 * Each implementation returns ALL available service levels for the given shipment
 * (e.g. FEDEX_GROUND, FEDEX_EXPRESS_SAVER, FEDEX_PRIORITY_OVERNIGHT).
 * The RateAggregator then selects the cheapest qualifying option across all carriers.
 *
 * Implementations must be thread-safe — multiple threads call getRates() concurrently
 * via the carrier-rate executor pool.
 */
public interface CarrierRateClient {

    /**
     * Fetch all available rates for the given shipment.
     * Returns an empty list (never null) if no rates are available.
     * Throws a runtime exception on non-retryable errors (e.g. invalid credentials).
     */
    List<CarrierRate> getRates(ShipmentRequest request);

    CarrierName getCarrierName();
}
