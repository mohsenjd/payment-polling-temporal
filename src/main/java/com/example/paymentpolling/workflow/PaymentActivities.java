package com.example.paymentpolling.workflow;

import com.example.paymentpolling.payment.PaymentStatus;
import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface PaymentActivities {
    /** Stores the provider's reference for the payment. Idempotent. */
    void recordPspReference(String paymentId, String pspReference);

    /**
     * @return true if the calling workflow moved the payment out of PENDING (in this attempt or an
     *         earlier attempt whose result was lost), i.e. the caller owns the notifications;
     *         false if someone else had already finalized it.
     */
    boolean finalizePayment(String paymentId, PaymentStatus status, String reason);
}
