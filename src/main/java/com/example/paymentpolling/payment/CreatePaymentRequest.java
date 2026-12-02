package com.example.paymentpolling.payment;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;

@ValidMoney
public record CreatePaymentRequest(
        @NotBlank String merchantId,
        @NotNull @DecimalMin("0.01") BigDecimal amount,
        /** ISO 4217, any case; checked with the amount by {@link ValidMoney}. */
        @NotBlank String currency,
        @NotBlank @Email String customerEmail,
        /** Optional; defaults to the built-in fake merchant endpoint. */
        @Size(max = 2048) @SafeCallbackUrl String merchantCallbackUrl) {
}
