package com.example.paymentpolling.settlement;

/** Ways the provider's settlement report and our records can disagree. */
public enum DiscrepancyKind {
    /** The report has a payment we have no record of. */
    UNKNOWN_PAYMENT,
    /** The provider settled it (money moved) but we have it FAILED, CANCELED, or EXPIRED and confirmed unpaid. */
    PAID_NOT_SUCCEEDED,
    /** We have it SUCCEEDED but the provider never reported settling it. */
    PAYMENT_MISSING_FROM_REPORT,
    /** The report has a refund we have no record of. */
    UNKNOWN_REFUND,
    /** The provider settled a refund we have as FAILED. */
    REFUND_NOT_SUCCEEDED,
    /** We have a refund SUCCEEDED that the provider never reported. */
    REFUND_MISSING_FROM_REPORT,
    /** Both agree it settled, for different amounts or currencies. */
    AMOUNT_MISMATCH,
    /** The cardholder's bank took the money back: the merchant has lost it, a person must follow up. */
    CHARGEBACK
}
