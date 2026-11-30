package com.example.paymentpolling.payment;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;

public record CreatePaymentRequest(
        @NotBlank String merchantId,
        @NotNull @DecimalMin("0.01") BigDecimal amount,
        @NotBlank @Size(min = 3, max = 3) String currency,
        @NotBlank @Email String customerEmail,
        /** Optional; defaults to the built-in fake merchant endpoint. */
        String merchantCallbackUrl) {
}
