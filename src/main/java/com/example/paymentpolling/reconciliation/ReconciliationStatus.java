package com.example.paymentpolling.reconciliation;

/**
 * <pre>
 * CHECKING ──► CONFIRMED_UNPAID   provider declined it: no money moved, nothing to do
 *     │──────► NOT_AT_PROVIDER    provider never had it: nothing to do
 *     └──────► NEEDS_ACTION ──► ACCEPTED   ops: provider settled it late, mark SUCCEEDED and notify
 *              (alerted)    │─► RESOLVED   ops: handled another way, with a note
 *                   ▲       └─► REFUNDING ──► REFUNDED   ops: give the money back through our own refund flow
 *                   └──── refund failed ──┘
 * </pre>
 */
public enum ReconciliationStatus {
    CHECKING,
    CONFIRMED_UNPAID,
    NOT_AT_PROVIDER,
    NEEDS_ACTION,
    REFUNDING,
    ACCEPTED,
    RESOLVED,
    REFUNDED;

    public boolean isOpen() {
        return this == CHECKING || this == NEEDS_ACTION || this == REFUNDING;
    }
}
