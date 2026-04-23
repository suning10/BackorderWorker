package com.example.backorder.model;

import jakarta.persistence.*;
import lombok.*;
import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "orders")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String customerId;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private OrderStatus status;

    // ── Shipping fields — populated when label is generated ───────────────────

    /** Carrier chosen by rate shopping (e.g. "UPS"). Null until label generated. */
    private String shippingCarrier;

    /** Carrier service name (e.g. "UPS_GROUND"). Null until label generated. */
    private String shippingService;

    /** Quoted shipping cost at time of label generation. Null until label generated. */
    @Column(precision = 10, scale = 2)
    private BigDecimal shippingCost;

    /** Carrier-issued tracking number. Null until label generated. */
    private String trackingNumber;

    /** Timestamp when the label was successfully generated. Null until label generated. */
    private Instant labelGeneratedAt;

    // ── Timestamps ────────────────────────────────────────────────────────────

    private Instant createdAt;
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        createdAt = Instant.now();
        updatedAt = Instant.now();
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
