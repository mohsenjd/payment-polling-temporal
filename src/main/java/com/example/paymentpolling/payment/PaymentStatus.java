package com.example.paymentpolling.payment;

public enum PaymentStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    /** We gave up polling before the provider reached a final state. */
    EXPIRED,
    /** Canceled at the merchant's (or support's) request before it settled; the provider confirmed. */
    CANCELED;

    public boolean isFinal() {
        return this != PENDING;
    }
}
