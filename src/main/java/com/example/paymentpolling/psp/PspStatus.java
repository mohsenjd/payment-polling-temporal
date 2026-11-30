package com.example.paymentpolling.psp;

/** Status values as the (fake) provider reports them. */
public enum PspStatus {
    PROCESSING,
    REQUIRES_ACTION,
    SUCCEEDED,
    DECLINED,
    ERROR;

    public boolean isFinal() {
        return this == SUCCEEDED || this == DECLINED || this == ERROR;
    }
}
