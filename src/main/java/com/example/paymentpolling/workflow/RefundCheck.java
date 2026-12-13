package com.example.paymentpolling.workflow;

import com.example.paymentpolling.refund.RefundStatus;

/** What a reconciliation workflow sees of the refund it is waiting for. {@code reason} only for FAILED. */
public record RefundCheck(RefundStatus status, String reason) {
}
