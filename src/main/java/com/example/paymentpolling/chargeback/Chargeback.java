package com.example.paymentpolling.chargeback;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * The cardholder's bank took a payment's money back. {@code reference} is the provider's for the chargeback;
 * {@code notifiedAt} is set once the customer email and merchant webhook were delivered (or dead-lettered).
 */
public record Chargeback(UUID id, UUID paymentId, String merchantId, String reference, BigDecimal amount,
                         String currency, Instant chargedBackAt, Instant recordedAt, Instant notifyStartedAt,
                         Instant notifiedAt) {
}
