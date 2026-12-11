package com.example.paymentpolling.psp;

/** A refund's status as the (fake) provider reports it. */
public enum PspRefundStatus {
    PENDING,
    SUCCEEDED,
    FAILED;

    public boolean isFinal() {
        return this != PENDING;
    }
}
