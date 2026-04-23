package com.example.backorder.shipping.fallback;

import com.example.backorder.shipping.model.CarrierName;
import com.example.backorder.shipping.model.CarrierRate;
import com.example.backorder.shipping.model.ShipmentPackage;
import com.example.backorder.shipping.model.ShipmentRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Static fallback rate table used when a carrier API is unavailable.
 *
 * Rates are approximate — based on published 2024/2025 carrier base rates and
 * should be updated quarterly when carriers release new rate cards.
 * In production, load from a CSV or database table instead of hardcoding.
 *
 * Zone calculation:
 *   Uses the difference between the first 3 digits of origin and destination ZIP codes
 *   as a proxy for geographic distance. This is a simplification — real carrier zone
 *   maps are ZIP-pair lookup tables published by each carrier.
 *
 *   diff 0–49   → zone 2  (same metro area)
 *   diff 50–99  → zone 3  (same region)
 *   diff 100–199→ zone 4
 *   diff 200–299→ zone 5
 *   diff 300–499→ zone 6
 *   diff 500–699→ zone 7
 *   diff 700+   → zone 8  (coast-to-coast)
 *
 * Rate formula: baseRate + max(0, weightLbs - 1) × ratePerAdditionalLb
 *   First pound is included in the base rate; each additional pound adds a small increment.
 */
@Component
@Slf4j
public class StaticRateTable {

    /**
     * Inner record representing one row in the rate table.
     * baseRate covers the first pound; each additional pound adds ratePerAdditionalLb.
     */
    private record RateEntry(double baseRate, double ratePerAdditionalLb, int transitDays) {}

    // ── Rate table: carrier → zone (2–8) → service name → RateEntry ────────────

    private static final Map<CarrierName, Map<Integer, Map<String, RateEntry>>> RATES = Map.of(

        CarrierName.FEDEX, Map.of(
            2, Map.of(
                "FEDEX_GROUND",            new RateEntry(8.50,  0.45, 1),
                "FEDEX_EXPRESS_SAVER",     new RateEntry(18.00, 1.10, 3),
                "FEDEX_PRIORITY_OVERNIGHT",new RateEntry(45.00, 1.90, 1)),
            3, Map.of(
                "FEDEX_GROUND",            new RateEntry(9.00,  0.45, 2),
                "FEDEX_EXPRESS_SAVER",     new RateEntry(20.00, 1.10, 3),
                "FEDEX_PRIORITY_OVERNIGHT",new RateEntry(48.00, 1.90, 1)),
            4, Map.of(
                "FEDEX_GROUND",            new RateEntry(9.75,  0.48, 3),
                "FEDEX_EXPRESS_SAVER",     new RateEntry(23.00, 1.15, 3),
                "FEDEX_PRIORITY_OVERNIGHT",new RateEntry(52.00, 1.95, 1)),
            5, Map.of(
                "FEDEX_GROUND",            new RateEntry(10.50, 0.50, 4),
                "FEDEX_EXPRESS_SAVER",     new RateEntry(26.00, 1.20, 3),
                "FEDEX_PRIORITY_OVERNIGHT",new RateEntry(57.00, 2.00, 1)),
            6, Map.of(
                "FEDEX_GROUND",            new RateEntry(11.75, 0.52, 5),
                "FEDEX_EXPRESS_SAVER",     new RateEntry(29.00, 1.25, 3),
                "FEDEX_PRIORITY_OVERNIGHT",new RateEntry(62.00, 2.05, 1)),
            7, Map.of(
                "FEDEX_GROUND",            new RateEntry(13.00, 0.55, 6),
                "FEDEX_EXPRESS_SAVER",     new RateEntry(32.00, 1.30, 3),
                "FEDEX_PRIORITY_OVERNIGHT",new RateEntry(66.00, 2.10, 1)),
            8, Map.of(
                "FEDEX_GROUND",            new RateEntry(15.00, 0.58, 7),
                "FEDEX_EXPRESS_SAVER",     new RateEntry(35.00, 1.35, 3),
                "FEDEX_PRIORITY_OVERNIGHT",new RateEntry(70.00, 2.15, 1))),

        CarrierName.UPS, Map.of(
            2, Map.of(
                "UPS_GROUND",              new RateEntry(7.99,  0.43, 1),
                "UPS_3_DAY_SELECT",        new RateEntry(17.50, 1.05, 3),
                "UPS_NEXT_DAY_AIR",        new RateEntry(42.00, 1.85, 1)),
            3, Map.of(
                "UPS_GROUND",              new RateEntry(8.50,  0.43, 2),
                "UPS_3_DAY_SELECT",        new RateEntry(19.00, 1.05, 3),
                "UPS_NEXT_DAY_AIR",        new RateEntry(45.00, 1.85, 1)),
            4, Map.of(
                "UPS_GROUND",              new RateEntry(9.25,  0.46, 3),
                "UPS_3_DAY_SELECT",        new RateEntry(22.00, 1.10, 3),
                "UPS_NEXT_DAY_AIR",        new RateEntry(49.00, 1.90, 1)),
            5, Map.of(
                "UPS_GROUND",              new RateEntry(10.00, 0.48, 4),
                "UPS_3_DAY_SELECT",        new RateEntry(25.00, 1.15, 3),
                "UPS_NEXT_DAY_AIR",        new RateEntry(54.00, 1.95, 1)),
            6, Map.of(
                "UPS_GROUND",              new RateEntry(11.25, 0.50, 5),
                "UPS_3_DAY_SELECT",        new RateEntry(27.50, 1.20, 3),
                "UPS_NEXT_DAY_AIR",        new RateEntry(58.00, 2.00, 1)),
            7, Map.of(
                "UPS_GROUND",              new RateEntry(12.50, 0.53, 6),
                "UPS_3_DAY_SELECT",        new RateEntry(30.00, 1.25, 3),
                "UPS_NEXT_DAY_AIR",        new RateEntry(62.00, 2.05, 1)),
            8, Map.of(
                "UPS_GROUND",              new RateEntry(14.50, 0.56, 7),
                "UPS_3_DAY_SELECT",        new RateEntry(32.00, 1.30, 3),
                "UPS_NEXT_DAY_AIR",        new RateEntry(65.00, 2.10, 1))),

        CarrierName.USPS, Map.of(
            2, Map.of(
                "USPS_GROUND_ADVANTAGE",      new RateEntry(6.79,  0.38, 2),
                "USPS_PRIORITY_MAIL",         new RateEntry(9.80,  0.80, 1),
                "USPS_PRIORITY_MAIL_EXPRESS", new RateEntry(29.00, 1.40, 1)),
            3, Map.of(
                "USPS_GROUND_ADVANTAGE",      new RateEntry(7.50,  0.38, 3),
                "USPS_PRIORITY_MAIL",         new RateEntry(11.00, 0.82, 2),
                "USPS_PRIORITY_MAIL_EXPRESS", new RateEntry(32.00, 1.40, 1)),
            4, Map.of(
                "USPS_GROUND_ADVANTAGE",      new RateEntry(8.25,  0.40, 4),
                "USPS_PRIORITY_MAIL",         new RateEntry(13.00, 0.85, 2),
                "USPS_PRIORITY_MAIL_EXPRESS", new RateEntry(36.00, 1.45, 1)),
            5, Map.of(
                "USPS_GROUND_ADVANTAGE",      new RateEntry(9.00,  0.42, 5),
                "USPS_PRIORITY_MAIL",         new RateEntry(15.00, 0.88, 3),
                "USPS_PRIORITY_MAIL_EXPRESS", new RateEntry(40.00, 1.50, 2)),
            6, Map.of(
                "USPS_GROUND_ADVANTAGE",      new RateEntry(10.00, 0.44, 6),
                "USPS_PRIORITY_MAIL",         new RateEntry(17.00, 0.90, 3),
                "USPS_PRIORITY_MAIL_EXPRESS", new RateEntry(44.00, 1.55, 2)),
            7, Map.of(
                "USPS_GROUND_ADVANTAGE",      new RateEntry(11.20, 0.46, 7),
                "USPS_PRIORITY_MAIL",         new RateEntry(19.00, 0.92, 3),
                "USPS_PRIORITY_MAIL_EXPRESS", new RateEntry(48.00, 1.60, 2)),
            8, Map.of(
                "USPS_GROUND_ADVANTAGE",      new RateEntry(13.00, 0.48, 8),
                "USPS_PRIORITY_MAIL",         new RateEntry(22.00, 0.95, 3),
                "USPS_PRIORITY_MAIL_EXPRESS", new RateEntry(52.00, 1.65, 2)))
    );

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Returns static rates for the given carrier and shipment.
     * Never returns an empty list — always produces at least one rate per service level.
     */
    public List<CarrierRate> lookup(CarrierName carrier, ShipmentRequest request) {
        int zone = calculateZone(request.getFromAddress().getZip(),
                                 request.getToAddress().getZip());
        double weightLbs = totalWeightLbs(request.getPackages());

        Map<String, RateEntry> serviceMap = RATES.get(carrier).get(zone);

        log.debug("[StaticRates] carrier={} zone={} weightLbs={:.2f}", carrier, zone, weightLbs);

        return serviceMap.entrySet().stream()
                .map(e -> toCarrierRate(carrier, e.getKey(), e.getValue(), weightLbs))
                .toList();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private CarrierRate toCarrierRate(CarrierName carrier, String serviceName,
                                      RateEntry entry, double weightLbs) {
        double additionalLbs = Math.max(0, weightLbs - 1.0);
        double total = entry.baseRate() + additionalLbs * entry.ratePerAdditionalLb();

        return CarrierRate.builder()
                .carrier(carrier)
                .serviceName(serviceName)
                .price(BigDecimal.valueOf(total).setScale(2, RoundingMode.HALF_UP))
                .estimatedDelivery(LocalDate.now().plusDays(entry.transitDays()))
                .transitDays(entry.transitDays())
                .fromStaticFallback(true)
                .build();
    }

    /**
     * Maps ZIP-prefix difference to a carrier zone (2–8).
     * Production replacement: load the carrier's published ZIP-pair zone chart from a CSV.
     */
    private int calculateZone(String fromZip, String toZip) {
        try {
            int from = Integer.parseInt(fromZip.trim().substring(0, 3));
            int to   = Integer.parseInt(toZip.trim().substring(0, 3));
            int diff = Math.abs(from - to);

            if (diff <  50) return 2;
            if (diff < 100) return 3;
            if (diff < 200) return 4;
            if (diff < 300) return 5;
            if (diff < 500) return 6;
            if (diff < 700) return 7;
            return 8;
        } catch (Exception e) {
            log.warn("[StaticRates] Could not parse ZIP codes ({} → {}), defaulting to zone 5",
                    fromZip, toZip);
            return 5;
        }
    }

    private double totalWeightLbs(List<ShipmentPackage> packages) {
        double totalOz = packages.stream().mapToDouble(ShipmentPackage::getWeightOz).sum();
        return totalOz / 16.0;
    }
}
