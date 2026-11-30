package com.example.paymentpolling.workflow;

import com.example.paymentpolling.payment.PaymentStatus;
import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface PaymentActivities {
    /** @return true if this call moved the payment out of PENDING; false if it was already final. */
    boolean finalizePayment(String paymentId, PaymentStatus status, String reason);
}
