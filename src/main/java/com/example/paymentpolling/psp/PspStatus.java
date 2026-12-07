package com.example.paymentpolling.psp;

/** Status values as the (fake) provider reports them. */
public enum PspStatus {
    PROCESSING,
    REQUIRES_ACTION,
    SUCCEEDED,
    DECLINED,
    ERROR,
    /** Canceled at our request before it settled. */
    CANCELED;

    public boolean isFinal() {
        return this == SUCCEEDED || this == DECLINED || this == ERROR || this == CANCELED;
    }
}
