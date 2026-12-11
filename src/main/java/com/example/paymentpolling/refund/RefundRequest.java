package com.example.paymentpolling.refund;

import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * @param amount in the payment's currency; omitted means everything that is left to refund
 * @param reason the merchant's own note, kept with the refund and shown to the customer
 */
public record RefundRequest(BigDecimal amount, @Size(max = 500) String reason) {
}
