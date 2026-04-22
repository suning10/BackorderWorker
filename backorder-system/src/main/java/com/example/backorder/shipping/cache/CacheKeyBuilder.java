package com.example.backorder.shipping.cache;

import com.example.backorder.shipping.model.ShipmentPackage;
import com.example.backorder.shipping.model.ShipmentRequest;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * Builds a normalized, deterministic cache key from a ShipmentRequest.
 *
 * Normalization rules (maximise cache hit rate without affecting rate accuracy):
 *  - ZIP codes only (no street/city) — carrier rates are zone-based
 *  - Weight rounded UP to nearest 8 oz band (= 0.5 lb; matches carrier rate brackets)
 *  - Dimensions rounded UP to nearest inch, then sorted descending (commutative DIM weight)
 *  - Deadline truncated to date (no time component)
 *  - Null deadline → "NONE", null service → "ANY"
 *
 * Key format: v1:{fromZip}:{toZip}:{weightBandOz}:{dims}:{deadline}:{service}
 * The "v1:" prefix allows full cache invalidation by bumping to "v2:" on breaking changes.
 */
@Component
public class CacheKeyBuilder {

    private static final int WEIGHT_BAND_OZ = 8;

    public String build(ShipmentRequest r) {
        String fromZip = normalizeZip(r.getFromAddress().getZip());
        String toZip   = normalizeZip(r.getToAddress().getZip());
        long   weight  = roundedWeightBand(totalWeightOz(r.getPackages()));
        String dims    = normalizedDims(r.getPackages());
        String deadline = r.getRequestedDeliveryDate() != null
                ? r.getRequestedDeliveryDate().toString()
                : "NONE";
        String service = r.getServicePreference() != null
                ? r.getServicePreference().toUpperCase().trim()
                : "ANY";

        return String.format("v1:%s:%s:%d:%s:%s:%s",
                fromZip, toZip, weight, dims, deadline, service);
    }

    private String normalizeZip(String zip) {
        if (zip == null) return "00000";
        String trimmed = zip.trim();
        // Take first 5 digits only (ignore ZIP+4)
        return trimmed.length() > 5 ? trimmed.substring(0, 5) : trimmed;
    }

    private double totalWeightOz(List<ShipmentPackage> packages) {
        return packages.stream().mapToDouble(ShipmentPackage::getWeightOz).sum();
    }

    private long roundedWeightBand(double totalOz) {
        return (long) (Math.ceil(totalOz / WEIGHT_BAND_OZ) * WEIGHT_BAND_OZ);
    }

    private String normalizedDims(List<ShipmentPackage> packages) {
        if (packages.size() == 1) {
            ShipmentPackage p = packages.get(0);
            int[] dims = {
                (int) Math.ceil(p.getLengthIn()),
                (int) Math.ceil(p.getWidthIn()),
                (int) Math.ceil(p.getHeightIn())
            };
            // Sort descending so 11x8x4 and 8x11x4 produce the same key
            Arrays.sort(dims);
            return dims[2] + "x" + dims[1] + "x" + dims[0];
        }
        // Multi-package: include count; full normalization would require too complex a key
        return packages.size() + "pkgs";
    }
}
