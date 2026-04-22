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

/**
 * FedEx Rate API v1 client.
 *
 * Real integration steps (replace the stub body in callFedExApi()):
 *  1. POST to /oauth/token with client_id + client_secret → get Bearer token
 *  2. POST to /rate/v1/rates/quotes with the request body below
 *  3. Parse rated shipment details from the response
 *
 * See: https://developer.fedex.com/api/en-us/catalog/rate/docs.html
 */
@Component
@Slf4j
public class FedExRateClient implements CarrierRateClient {

    private final RestClient restClient;
    private final String clientId;
    private final String clientSecret;
    private final String accountNumber;

    public FedExRateClient(
            @Qualifier("fedexRestClient") RestClient restClient,
            @Value("${shipping.fedex.client-id}") String clientId,
            @Value("${shipping.fedex.client-secret}") String clientSecret,
            @Value("${shipping.fedex.account-number}") String accountNumber) {
        this.restClient = restClient;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.accountNumber = accountNumber;
    }

    @Override
    public List<CarrierRate> getRates(ShipmentRequest request) {
        log.debug("[FedEx] Requesting rates: {} → {}", request.getFromAddress().getZip(),
                request.getToAddress().getZip());

        // TODO: replace with real FedEx API call
        // String token = getOAuthToken();
        // Map<String, Object> body = buildRateRequestBody(request);
        // FedExRateResponse response = restClient.post()
        //         .uri("/rate/v1/rates/quotes")
        //         .header("Authorization", "Bearer " + token)
        //         .header("X-locale", "en_US")
        //         .body(body)
        //         .retrieve()
        //         .body(FedExRateResponse.class);
        // return parseRates(response);

        return stubRates(request);
    }

    @Override
    public CarrierName getCarrierName() {
        return CarrierName.FEDEX;
    }

    // ── Stub — replace with real API call ────────────────────────────────────

    private List<CarrierRate> stubRates(ShipmentRequest req) {
        LocalDate today = LocalDate.now();
        return List.of(
            CarrierRate.builder()
                .carrier(CarrierName.FEDEX)
                .serviceName("FEDEX_GROUND")
                .price(new BigDecimal("8.49"))
                .estimatedDelivery(today.plusDays(5))
                .transitDays(5)
                .build(),
            CarrierRate.builder()
                .carrier(CarrierName.FEDEX)
                .serviceName("FEDEX_EXPRESS_SAVER")
                .price(new BigDecimal("19.99"))
                .estimatedDelivery(today.plusDays(3))
                .transitDays(3)
                .build(),
            CarrierRate.builder()
                .carrier(CarrierName.FEDEX)
                .serviceName("FEDEX_PRIORITY_OVERNIGHT")
                .price(new BigDecimal("54.99"))
                .estimatedDelivery(today.plusDays(1))
                .transitDays(1)
                .build()
        );
    }

    // ── Helpers for real API (wire up when credentials are available) ─────────

    /**
     * Builds the FedEx /rate/v1/rates/quotes request body.
     * Reference: FedEx Rate Quotes API spec.
     */
    private Map<String, Object> buildRateRequestBody(ShipmentRequest req) {
        ShipmentPackage pkg = req.getPackages().get(0); // simplify to first package
        return Map.of(
            "accountNumber", Map.of("value", accountNumber),
            "requestedShipment", Map.of(
                "shipper",   Map.of("address", Map.of("postalCode", req.getFromAddress().getZip(),
                                                       "countryCode", req.getFromAddress().getCountry())),
                "recipient", Map.of("address", Map.of("postalCode", req.getToAddress().getZip(),
                                                       "countryCode", req.getToAddress().getCountry())),
                "pickupType", "DROPOFF_AT_FEDEX_LOCATION",
                "requestedPackageLineItems", List.of(Map.of(
                    "weight",     Map.of("units", "OZ", "value", pkg.getWeightOz()),
                    "dimensions", Map.of("length", (int) Math.ceil(pkg.getLengthIn()),
                                         "width",  (int) Math.ceil(pkg.getWidthIn()),
                                         "height", (int) Math.ceil(pkg.getHeightIn()),
                                         "units",  "IN")
                ))
            )
        );
    }
}
