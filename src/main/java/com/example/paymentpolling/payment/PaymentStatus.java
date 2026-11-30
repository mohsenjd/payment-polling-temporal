package com.example.paymentpolling.payment;

public enum PaymentStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    /** We gave up polling before the provider reached a final state. */
    EXPIRED;

    public boolean isFinal() {
        return this != PENDING;
    }
}
