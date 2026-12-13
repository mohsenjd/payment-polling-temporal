package com.example.paymentpolling.audit;

/** Everything that is audited. */
public enum AuditAction {
    PAYMENT_CANCEL_REQUESTED,
    REFUND_REQUESTED,
    LATE_SUCCESS_ACCEPTED,
    RECONCILIATION_RESOLVED,
    RECONCILIATION_REFUNDED,
    DEAD_LETTER_REPLAY_STARTED,
    DEAD_LETTER_RESOLVED,
    API_KEY_CREATED,
    API_KEY_REVOKED
}
