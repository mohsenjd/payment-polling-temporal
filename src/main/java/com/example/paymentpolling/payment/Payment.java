package com.example.paymentpolling.payment;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payments")
public class Payment {

    @Id
    private UUID id;

    @Column(nullable = false, length = 64)
    private String merchantId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Column(nullable = false, length = 320)
    private String customerEmail;

    /** Null: the merchant's webhook URL at send time. */
    @Column(length = 2048)
    private String merchantCallbackUrl;

    /** Reference the payment provider gave us; used for polling. */
    @Column(length = 128, unique = true)
    private String pspReference;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private PaymentStatus status;

    @Column(length = 1000)
    private String failureReason;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant finalizedAt;

    /** Who finalized it, e.g. the tracking workflow's ID. See {@link PaymentRepository#finalizeIfPending}. */
    @Column(length = 255)
    private String finalizedBy;

    /** Client's Idempotency-Key, unique per merchant; null if the client sent none. */
    @Column(length = 255)
    private String idempotencyKey;

    /** SHA-256 of the normalised create request, set together with {@link #idempotencyKey}. */
    @Column(length = 64)
    private String requestHash;

    @Version
    private long version;

    protected Payment() {
    }

    public Payment(String merchantId, BigDecimal amount, String currency, String customerEmail, String merchantCallbackUrl) {
        this(merchantId, amount, currency, customerEmail, merchantCallbackUrl, null, null);
    }

    public Payment(String merchantId, BigDecimal amount, String currency, String customerEmail, String merchantCallbackUrl,
                   String idempotencyKey, String requestHash) {
        this.idempotencyKey = idempotencyKey;
        this.requestHash = requestHash;
        this.id = UUID.randomUUID();
        this.merchantId = merchantId;
        this.amount = amount;
        this.currency = currency;
        this.customerEmail = customerEmail;
        this.merchantCallbackUrl = merchantCallbackUrl;
        this.status = PaymentStatus.PENDING;
        this.createdAt = Instant.now();
    }

    public void assignPspReference(String pspReference) {
        this.pspReference = pspReference;
    }

    public UUID getId() { return id; }
    public String getMerchantId() { return merchantId; }
    public BigDecimal getAmount() { return amount; }
    public String getCurrency() { return currency; }
    public String getCustomerEmail() { return customerEmail; }
    public String getMerchantCallbackUrl() { return merchantCallbackUrl; }
    public String getPspReference() { return pspReference; }
    public PaymentStatus getStatus() { return status; }
    public String getFailureReason() { return failureReason; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getFinalizedAt() { return finalizedAt; }
    public String getFinalizedBy() { return finalizedBy; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestHash() { return requestHash; }
}
