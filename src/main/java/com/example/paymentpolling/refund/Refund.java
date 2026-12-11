package com.example.paymentpolling.refund;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Money going back to the customer for (part of) a succeeded payment. */
@Entity
@Table(name = "refunds")
public class Refund {

    @Id
    private UUID id;

    @Column(nullable = false)
    private UUID paymentId;

    @Column(nullable = false, length = 64)
    private String merchantId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private RefundStatus status;

    /** The provider's reference for the refund. */
    @Column(length = 128, unique = true)
    private String pspReference;

    @Column(length = 1000)
    private String failureReason;

    @Column(length = 500)
    private String reason;

    @Column(nullable = false, length = 200)
    private String requestedBy;

    @Column(length = 255)
    private String idempotencyKey;

    @Column(length = 64)
    private String requestHash;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant finalizedAt;

    @Column(length = 255)
    private String finalizedBy;

    @Version
    private long version;

    protected Refund() {
    }

    public Refund(UUID paymentId, String merchantId, BigDecimal amount, String currency, String reason, String requestedBy,
                  String idempotencyKey, String requestHash) {
        this.id = UUID.randomUUID();
        this.paymentId = paymentId;
        this.merchantId = merchantId;
        this.amount = amount;
        this.currency = currency;
        this.reason = reason;
        this.requestedBy = requestedBy;
        this.idempotencyKey = idempotencyKey;
        this.requestHash = requestHash;
        this.status = RefundStatus.PENDING;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UUID getPaymentId() { return paymentId; }
    public String getMerchantId() { return merchantId; }
    public BigDecimal getAmount() { return amount; }
    public String getCurrency() { return currency; }
    public RefundStatus getStatus() { return status; }
    public String getPspReference() { return pspReference; }
    public String getFailureReason() { return failureReason; }
    public String getReason() { return reason; }
    public String getRequestedBy() { return requestedBy; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestHash() { return requestHash; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getFinalizedAt() { return finalizedAt; }
    public String getFinalizedBy() { return finalizedBy; }
}
