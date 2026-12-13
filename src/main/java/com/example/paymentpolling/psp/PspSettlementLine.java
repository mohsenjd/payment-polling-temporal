package com.example.paymentpolling.psp;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * One line of the provider's daily settlement report: money that moved that day.
 *
 * @param type             PAYMENT (a payment settled), REFUND (a refund settled) or CHARGEBACK (the cardholder's bank
 *                         took a payment back)
 * @param reference        the provider's id of the payment, refund or chargeback
 * @param paymentReference the provider's id of the payment it concerns
 * @param clientReference  the idempotency key we sent: our payment id (PAYMENT, CHARGEBACK) or refund id (REFUND)
 * @param amount           what the provider settled, always positive
 */
public record PspSettlementLine(String type, String reference, String paymentReference, String clientReference,
                                BigDecimal amount, String currency, Instant settledAt) {
}
