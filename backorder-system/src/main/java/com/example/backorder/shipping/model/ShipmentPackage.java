package com.example.backorder.shipping.model;

import jakarta.validation.constraints.Positive;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShipmentPackage {

    /** Weight in ounces. */
    @Positive
    private double weightOz;

    /** Dimensions in inches. */
    @Positive
    private double lengthIn;

    @Positive
    private double widthIn;

    @Positive
    private double heightIn;
}
