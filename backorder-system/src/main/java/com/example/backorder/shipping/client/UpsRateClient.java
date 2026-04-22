package com.example.backorder.shipping.client;

import com.example.backorder.shipping.model.CarrierName;
import com.example.backorder.shipping.model.CarrierRate;
import com.example.backorder.shipping.model.ShipmentPackage;
import com.example.backorder.shipping.model.ShipmentRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * UPS Rating API v1 client.
 *
 * Real integration steps (replace the stub body in callUpsApi()):
 *  1. POST to /security/v1/oauth/token (client_credentials grant) → Bearer token
 *     Cache the token; it expires in 14 400 s (4 h). Use AtomicReference<TokenEntry>
 *     with an expiry timestamp to avoid redundant refresh calls.
 *  2. POST to /api/rating/v1/Shop (returns all service levels in one call)
 *  3. Parse RatedShipment array from response
 *
 * See: https://developer.ups.com/api/reference/rating/business-rules
 */
@Component
@Slf4j
public class UpsRateClient implements CarrierRateClient {

    private final RestClient restClient;
    private final String clientId;
    private final String clientSecret;

    /**
     * Cached OAuth token. Replace null check with proper expiry tracking in production.
     * UPS tokens are valid for 4 hours; refresh proactively before expiry.
     */
    private final AtomicReference<String> cachedToken = new AtomicReference<>();

    public UpsRateClient(
            @Qualifier("upsRestClient") RestClient restClient,
            @Value("${shipping.ups.client-id}") String clientId,
            @Value("${shipping.ups.client-secret}") String clientSecret) {
        this.restClient = restClient;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    @Override
    public List<CarrierRate> getRates(ShipmentRequest request) {
        log.debug("[UPS] Requesting rates: {} → {}", request.getFromAddress().getZip(),
                request.getToAddress().getZip());

        // TODO: replace with real UPS API call
        // String token = getOrRefreshToken();
        // Map<String, Object> body = buildRatingRequestBody(request);
        // UpsRatingResponse response = restClient.post()
        //         .uri("/api/rating/v1/Shop")
        //         .header("Authorization", "Bearer " + token)
        //         .body(body)
        //         .retrieve()
        //         .body(UpsRatingResponse.class);
        // return parseRates(response);

        return stubRates(request);
    }

    @Override
    public CarrierName getCarrierName() {
        return CarrierName.UPS;
    }

    // ── Stub — replace with real API call ────────────────────────────────────

    private List<CarrierRate> stubRates(ShipmentRequest req) {
        LocalDate today = LocalDate.now();
        return List.of(
            CarrierRate.builder()
                .carrier(CarrierName.UPS)
                .serviceName("UPS_GROUND")
                .price(new BigDecimal("7.99"))
                .estimatedDelivery(today.plusDays(5))
                .transitDays(5)
                .build(),
            CarrierRate.builder()
                .carrier(CarrierName.UPS)
                .serviceName("UPS_3_DAY_SELECT")
                .price(new BigDecimal("17.50"))
                .estimatedDelivery(today.plusDays(3))
                .transitDays(3)
                .build(),
            CarrierRate.builder()
                .carrier(CarrierName.UPS)
                .serviceName("UPS_NEXT_DAY_AIR")
                .price(new BigDecimal("49.99"))
                .estimatedDelivery(today.plusDays(1))
                .transitDays(1)
                .build()
        );
    }

    // ── Helpers for real API (wire up when credentials are available) ─────────

    private Map<String, Object> buildRatingRequestBody(ShipmentRequest req) {
        ShipmentPackage pkg = req.getPackages().get(0);
        return Map.of(
            "RateRequest", Map.of(
                "Shipment", Map.of(
                    "Shipper",   Map.of("ShipperNumber", clientId,
                                        "Address", Map.of("PostalCode", req.getFromAddress().getZip(),
                                                          "CountryCode", req.getFromAddress().getCountry())),
                    "ShipTo",   Map.of("Address", Map.of("PostalCode", req.getToAddress().getZip(),
                                                         "CountryCode", req.getToAddress().getCountry())),
                    "ShipFrom", Map.of("Address", Map.of("PostalCode", req.getFromAddress().getZip(),
                                                         "CountryCode", req.getFromAddress().getCountry())),
                    "Package", Map.of(
                        "PackagingType", Map.of("Code", "02"),  // Customer Supplied Package
                        "PackageWeight", Map.of("UnitOfMeasurement", Map.of("Code", "OZS"),
                                                "Weight", String.valueOf(pkg.getWeightOz()))
                    )
                )
            )
        );
    }
}
