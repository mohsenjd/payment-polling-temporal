package com.example.paymentpolling.deadletter;

public enum DeadLetterStatus {
    /** Needs attention: replay it or resolve it by hand. */
    OPEN,
    /** A replay delivered it. */
    REPLAYED,
    /** Closed by a person without delivering (e.g. merchant confirmed out of band). */
    RESOLVED
}
