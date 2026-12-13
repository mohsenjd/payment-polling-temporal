package com.example.paymentpolling.merchant;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Body of the webhook we send to merchants when a payment or a refund reaches a final state, or a payment is charged
 * back. For refund events ({@code refund.succeeded}, {@code refund.failed}) {@code refundId} is set and amount, status
 * and failureReason are the refund's. For {@code payment.charged_back}, {@code chargebackId} is set, status is
 * {@code CHARGED_BACK}, and amount and occurredAt are the chargeback's. For payment events both are null.
 */
public record MerchantNotification(String eventId, String type, UUID paymentId, String merchantId,
                                   BigDecimal amount, String currency, String status, String failureReason,
                                   Instant occurredAt, UUID refundId, UUID chargebackId) {

    /** A payment event. */
    public MerchantNotification(String eventId, String type, UUID paymentId, String merchantId, BigDecimal amount,
                                String currency, String status, String failureReason, Instant occurredAt) {
        this(eventId, type, paymentId, merchantId, amount, currency, status, failureReason, occurredAt, null, null);
    }

    /** A refund event. */
    public MerchantNotification(String eventId, String type, UUID paymentId, String merchantId, BigDecimal amount,
                                String currency, String status, String failureReason, Instant occurredAt, UUID refundId) {
        this(eventId, type, paymentId, merchantId, amount, currency, status, failureReason, occurredAt, refundId, null);
    }
}
