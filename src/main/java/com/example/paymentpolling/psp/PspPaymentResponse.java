package com.example.paymentpolling.psp;

import java.math.BigDecimal;

public record PspPaymentResponse(String reference, String clientReference, BigDecimal amount, String currency,
                                 PspStatus status, String declineReason) {
}
