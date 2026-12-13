package com.example.paymentpolling.payment;

import com.example.paymentpolling.chargeback.Chargeback;
import com.example.paymentpolling.chargeback.ChargebackView;
import com.example.paymentpolling.workflow.TrackingProgress;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * API view of a payment, enriched with live progress queried from the workflow. {@code chargeback} is set if the
 * cardholder's bank took the money back (status stays SUCCEEDED: it was paid, then reversed). {@code tracking} is null once the
 * workflow has completed (final payment, notifications done; its history stays in the Temporal UI), or if it
 * hasn't started or can't be reached.
 */
public record PaymentView(
        UUID id,
        String merchantId,
        BigDecimal amount,
        String currency,
        String pspReference,
        PaymentStatus status,
        String failureReason,
        Instant createdAt,
        Instant finalizedAt,
        TrackingProgress tracking,
        ChargebackView chargeback) {

    public static PaymentView of(Payment p, TrackingProgress tracking) {
        return of(p, tracking, null);
    }

    public static PaymentView of(Payment p, TrackingProgress tracking, Chargeback chargeback) {
        return new PaymentView(p.getId(), p.getMerchantId(), p.getAmount(), p.getCurrency(), p.getPspReference(),
                p.getStatus(), p.getFailureReason(), p.getCreatedAt(), p.getFinalizedAt(), tracking,
                ChargebackView.of(chargeback));
    }
}
