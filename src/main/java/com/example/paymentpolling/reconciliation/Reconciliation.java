package com.example.paymentpolling.reconciliation;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/** One per EXPIRED payment. Written only by its reconciliation workflow's activities. */
@Entity
@Table(name = "reconciliations")
public class Reconciliation {

    @Id
    private UUID paymentId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private ReconciliationStatus status;

    @Column(length = 24)
    private String providerStatus;

    @Column(length = 128)
    private String pspReference;

    @Column(length = 1000)
    private String detail;

    @Column(length = 1000)
    private String resolutionNote;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    private Instant closedAt;

    /** The latest refund made from this case (REFUNDING, REFUNDED, or a failed one back in NEEDS_ACTION). */
    private UUID refundId;

    @Version
    private long version;

    protected Reconciliation() {
    }

    public UUID getPaymentId() { return paymentId; }
    public ReconciliationStatus getStatus() { return status; }
    public String getProviderStatus() { return providerStatus; }
    public String getPspReference() { return pspReference; }
    public String getDetail() { return detail; }
    public String getResolutionNote() { return resolutionNote; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getClosedAt() { return closedAt; }
    public UUID getRefundId() { return refundId; }
}
