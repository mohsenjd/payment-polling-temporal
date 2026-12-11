package com.example.paymentpolling.psp;

import java.math.BigDecimal;

/** A refund as the provider reports it. */
public record PspRefundResponse(String reference, String paymentReference, BigDecimal amount, String currency,
                                PspRefundStatus status, String failureReason) {
}
