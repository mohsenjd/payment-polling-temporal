package com.example.paymentpolling.refund;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** API view of a refund. */
public record RefundView(UUID id, UUID paymentId, BigDecimal amount, String currency, RefundStatus status,
                         String failureReason, String reason, String pspReference, String requestedBy,
                         Instant createdAt, Instant finalizedAt) {

    public static RefundView of(Refund r) {
        return new RefundView(r.getId(), r.getPaymentId(), r.getAmount(), r.getCurrency(), r.getStatus(),
                r.getFailureReason(), r.getReason(), r.getPspReference(), r.getRequestedBy(), r.getCreatedAt(),
                r.getFinalizedAt());
    }
}
