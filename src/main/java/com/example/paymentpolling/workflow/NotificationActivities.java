package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface NotificationActivities {
    void sendCustomerEmail(String paymentId);

    void notifyMerchant(String paymentId);

    /** Tells the customer of the payment that the refund went through, or didn't. */
    void sendRefundEmail(String refundId);

    /** {@code refund.succeeded} / {@code refund.failed} to the payment's callback URL; event id {@code <refundId>:<STATUS>}. */
    void notifyMerchantOfRefund(String refundId);
}
