package com.example.paymentpolling.workflow;

import com.example.paymentpolling.refund.RefundStatus;
import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface RefundActivities {

    /** Stores the provider's reference for the refund. Idempotent. */
    void recordRefundPspReference(String refundId, String pspReference);

    /**
     * Moves the refund out of PENDING. Returns true if this workflow did (now, or in an earlier attempt whose result
     * was lost), i.e. it owns the notifications.
     */
    boolean finalizeRefund(String refundId, RefundStatus status, String reason);
}
