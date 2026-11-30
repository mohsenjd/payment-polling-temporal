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

    @Column(nullable = false)
    private String merchantId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Column(nullable = false)
    private String customerEmail;

    @Column(nullable = false)
    private String merchantCallbackUrl;

    /** Reference the payment provider gave us; used for polling. */
    private String pspReference;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;

    private String failureReason;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant finalizedAt;

    @Version
    private long version;

    protected Payment() {
    }

    public Payment(String merchantId, BigDecimal amount, String currency, String customerEmail, String merchantCallbackUrl) {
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
}
