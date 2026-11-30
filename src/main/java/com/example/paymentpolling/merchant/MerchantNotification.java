package com.example.paymentpolling.merchant;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Body of the webhook we send to merchants when a payment reaches a final state. */
public record MerchantNotification(String eventId, String type, UUID paymentId, String merchantId,
                                   BigDecimal amount, String currency, String status, String failureReason,
                                   Instant occurredAt) {
}
