package com.example.backorder.shipping.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CarrierRate {

    private CarrierName carrier;

    /** Carrier-specific service name, e.g. "FEDEX_GROUND", "UPS_NEXT_DAY_AIR". */
    private String serviceName;

    private BigDecimal price;

    @Builder.Default
    private String currency = "USD";

    private LocalDate estimatedDelivery;
    private int transitDays;

    /**
     * True when estimatedDelivery is on or before the requested deadline.
     * Set by RateAggregator after all rates are collected.
     */
    private boolean meetsDeadline;
}
