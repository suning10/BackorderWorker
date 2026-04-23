package com.example.backorder.shipping.service;

import com.example.backorder.shipping.model.CarrierRate;
import com.example.backorder.shipping.model.ShippingRateResponse;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;

/**
 * Pure aggregation logic — no HTTP calls, no Spring state.
 *
 * Given the flat list of rates from all carriers:
 *  1. Mark each rate with whether it meets the delivery deadline
 *  2. Sort all rates by price ascending
 *  3. Pick the cheapest rate that meets the deadline (or cheapest overall if no deadline)
 */
@Component
public class RateAggregator {

    public ShippingRateResponse aggregate(
            List<CarrierRate> allRates,
            LocalDate deadline,
            boolean partialResult,
            long processingMs,
            boolean fromCache) {

        // Mark deadline compliance and sort by price
        List<CarrierRate> sorted = allRates.stream()
                .map(r -> {
                    boolean meets = deadline == null || !r.getEstimatedDelivery().isAfter(deadline);
                    return r.toBuilder().meetsDeadline(meets).build();
                })
                .sorted(Comparator.comparing(CarrierRate::getPrice,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();

        // Cheapest qualifying: meets deadline if one is set, else just cheapest overall
        CarrierRate cheapest = sorted.stream()
                .filter(r -> deadline == null || r.isMeetsDeadline())
                .findFirst()
                .orElse(null);

        return ShippingRateResponse.builder()
                .allRates(sorted)
                .cheapest(cheapest)
                .partialResult(partialResult)
                .fromCache(fromCache)
                .processingMs(processingMs)
                .queriedAt(Instant.now())
                .build();
    }
}
