package com.example.backorder.shipping.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * RabbitMQ message payload for async shipping rate requests.
 * Must be a plain POJO (no-arg constructor) for Jackson deserialization.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ShippingRateRequestMessage {

    /** UUID linking this request to its result — pass through to the downstream system. */
    private String correlationId;

    private ShipmentRequest request;

    /**
     * Order to update after label generation. Null when the rate request
     * is made outside the order fulfillment flow (e.g. ops tooling, integration tests).
     */
    private Long orderId;

    private Instant submittedAt;
}
