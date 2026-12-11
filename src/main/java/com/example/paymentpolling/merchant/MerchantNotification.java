package com.example.paymentpolling.merchant;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Body of the webhook we send to merchants when a payment or a refund reaches a final state. For refund events
 * ({@code refund.succeeded}, {@code refund.failed}) {@code refundId} is set and amount, status and failureReason are
 * the refund's; for payment events it is null.
 */
public record MerchantNotification(String eventId, String type, UUID paymentId, String merchantId,
                                   BigDecimal amount, String currency, String status, String failureReason,
                                   Instant occurredAt, UUID refundId) {

    /** A payment event. */
    public MerchantNotification(String eventId, String type, UUID paymentId, String merchantId, BigDecimal amount,
                                String currency, String status, String failureReason, Instant occurredAt) {
        this(eventId, type, paymentId, merchantId, amount, currency, status, failureReason, occurredAt, null);
    }
}
