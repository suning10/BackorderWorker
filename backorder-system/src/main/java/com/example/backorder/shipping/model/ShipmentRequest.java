package com.example.backorder.shipping.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShipmentRequest {

    @NotNull @Valid
    private Address fromAddress;

    @NotNull @Valid
    private Address toAddress;

    @NotEmpty @Valid
    private List<ShipmentPackage> packages;

    /**
     * Latest acceptable delivery date.
     * Null means "return cheapest regardless of transit time".
     */
    private LocalDate requestedDeliveryDate;

    /**
     * Optional service-level preference: "GROUND", "EXPRESS", "OVERNIGHT".
     * Null means all service levels are considered.
     */
    private String servicePreference;
}
