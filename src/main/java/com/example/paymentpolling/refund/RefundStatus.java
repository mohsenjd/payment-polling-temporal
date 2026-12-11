package com.example.paymentpolling.refund;

public enum RefundStatus {
    /** Sent to the provider (or about to be); waiting for its answer. Counts against what's left to refund. */
    PENDING,
    SUCCEEDED,
    /** The provider refused or failed it; no money moved, and the amount can be refunded again. */
    FAILED;

    public boolean isFinal() {
        return this != PENDING;
    }
}
