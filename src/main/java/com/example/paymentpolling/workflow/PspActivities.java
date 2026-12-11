package com.example.paymentpolling.workflow;

import com.example.paymentpolling.psp.PspPaymentResponse;
import com.example.paymentpolling.psp.PspRefundResponse;
import io.temporal.activity.ActivityInterface;
import java.math.BigDecimal;

@ActivityInterface
public interface PspActivities {
    /**
     * Submits the payment to the provider using the payment ID as idempotency key, so retries
     * (including a retry after a lost response) return the same provider reference.
     */
    String createPayment(String paymentId, BigDecimal amount, String currency);

    PspPaymentResponse fetchStatus(String pspReference);

    /**
     * Asks the provider to cancel; returns the payment afterwards (CANCELED, or its final status if it had already
     * settled). An unknown reference fails like {@link #fetchStatus}.
     */
    PspPaymentResponse cancelPayment(String pspReference);

    /**
     * Asks the provider to refund (part of) a payment, with the refund ID as idempotency key, so a retry after a lost
     * response returns the same refund. A refusal (4xx, e.g. more than is left) fails non-retryably as
     * {@code PspActivitiesImpl.REJECTED}.
     */
    PspRefundResponse createRefund(String paymentPspReference, String refundId, BigDecimal amount, String currency);

    /** The refund's current state; an unknown reference fails like {@link #fetchStatus}. */
    PspRefundResponse fetchRefund(String pspRefundReference);

    /** The provider's record of our payment, looked up by our id; null if the provider has none. */
    PspPaymentResponse findByClientReference(String paymentId);
}
