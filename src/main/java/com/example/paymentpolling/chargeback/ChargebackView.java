package com.example.paymentpolling.chargeback;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** A payment's chargeback, as the payment API shows it. */
public record ChargebackView(UUID id, String reference, BigDecimal amount, String currency, Instant chargedBackAt) {

    public static ChargebackView of(Chargeback c) {
        return c == null ? null : new ChargebackView(c.id(), c.reference(), c.amount(), c.currency(), c.chargedBackAt());
    }
}
