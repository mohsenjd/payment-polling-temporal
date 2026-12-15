package com.example.paymentpolling.settlement;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What settled for one merchant on one UTC day, from the provider's settlement report: every line that moved its
 * money, and per currency the gross, the refunds and chargebacks taken back, and the net. Amounts are what the
 * provider settled (which can differ from what we recorded: ops see that as a discrepancy).
 */
public record Statement(String merchantId, LocalDate date, Instant reconciledAt, List<Total> totals, List<Item> items) {

    /** One report line. {@code type}: PAYMENT, REFUND or CHARGEBACK; {@code amount} is always positive. */
    public record Item(String type, Instant settledAt, String reference, UUID paymentId, UUID refundId,
                       String idempotencyKey, BigDecimal amount, String currency) {
    }

    /** {@code net} = payments - refunds - chargebacks. */
    public record Total(String currency, int paymentCount, BigDecimal payments, int refundCount, BigDecimal refunds,
                        int chargebackCount, BigDecimal chargebacks, BigDecimal net) {
    }
}
