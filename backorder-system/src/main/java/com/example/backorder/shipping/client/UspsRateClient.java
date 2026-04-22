package com.example.backorder.shipping.client;

import com.example.backorder.shipping.model.CarrierName;
import com.example.backorder.shipping.model.CarrierRate;
import com.example.backorder.shipping.model.ShipmentRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * USPS Prices API client (OAuth 2.0, Jan 2024+ API).
 *
 * Real integration steps (replace the stub body):
 *  1. POST to /oauth2/v3/token (client_credentials) → Bearer token (valid 3600s)
 *  2. POST to /prices/v3/base-rates/search with the request body
 *  3. Filter returned services by acceptable service names (see USPS docs)
 *
 * See: https://developer.usps.com/apis
 */
@Component
@Slf4j
public class UspsRateClient implements CarrierRateClient {

    private final RestClient restClient;
    private final String clientId;
    private final String clientSecret;

    public UspsRateClient(
            @Qualifier("uspsRestClient") RestClient restClient,
            @Value("${shipping.usps.client-id}") String clientId,
            @Value("${shipping.usps.client-secret}") String clientSecret) {
        this.restClient = restClient;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    @Override
    public List<CarrierRate> getRates(ShipmentRequest request) {
        log.debug("[USPS] Requesting rates: {} → {}", request.getFromAddress().getZip(),
                request.getToAddress().getZip());

        // TODO: replace with real USPS API call
        // String token = getOAuthToken();
        // UspsRateResponse response = restClient.post()
        //         .uri("/prices/v3/base-rates/search")
        //         .header("Authorization", "Bearer " + token)
        //         .body(buildRequestBody(request))
        //         .retrieve()
        //         .body(UspsRateResponse.class);
        // return parseRates(response);

        return stubRates(request);
    }

    @Override
    public CarrierName getCarrierName() {
        return CarrierName.USPS;
    }

    // ── Stub — replace with real API call ────────────────────────────────────

    private List<CarrierRate> stubRates(ShipmentRequest req) {
        LocalDate today = LocalDate.now();
        return List.of(
            CarrierRate.builder()
                .carrier(CarrierName.USPS)
                .serviceName("USPS_GROUND_ADVANTAGE")
                .price(new BigDecimal("6.79"))
                .estimatedDelivery(today.plusDays(5))
                .transitDays(5)
                .build(),
            CarrierRate.builder()
                .carrier(CarrierName.USPS)
                .serviceName("USPS_PRIORITY_MAIL")
                .price(new BigDecimal("11.20"))
                .estimatedDelivery(today.plusDays(3))
                .transitDays(3)
                .build(),
            CarrierRate.builder()
                .carrier(CarrierName.USPS)
                .serviceName("USPS_PRIORITY_MAIL_EXPRESS")
                .price(new BigDecimal("37.90"))
                .estimatedDelivery(today.plusDays(1))
                .transitDays(1)
                .build()
        );
    }
}
