package com.example.paymentpolling.payment;

import com.example.paymentpolling.workflow.TrackingProgress;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** API view of a payment, enriched with live polling progress queried from the workflow. */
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
        TrackingProgress tracking) {

    public static PaymentView of(Payment p, TrackingProgress tracking) {
        return new PaymentView(p.getId(), p.getMerchantId(), p.getAmount(), p.getCurrency(), p.getPspReference(),
                p.getStatus(), p.getFailureReason(), p.getCreatedAt(), p.getFinalizedAt(), tracking);
    }
}
