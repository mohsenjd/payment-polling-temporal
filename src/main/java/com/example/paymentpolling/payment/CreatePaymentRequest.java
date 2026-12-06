package com.example.paymentpolling.payment;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;

@ValidMoney
public record CreatePaymentRequest(
        /** Optional: the merchant is the API key's owner. If sent, it must match (403 otherwise). */
        @Size(max = 64) String merchantId,
        @NotNull @DecimalMin("0.01") BigDecimal amount,
        /** ISO 4217, any case; checked with the amount by {@link ValidMoney}. */
        @NotBlank String currency,
        @NotBlank @Email String customerEmail,
        /** Optional; defaults to the built-in fake merchant endpoint. */
        @Size(max = 2048) @SafeCallbackUrl String merchantCallbackUrl) {

    /** The same request, for the authenticated merchant. */
    public CreatePaymentRequest forMerchant(String id) {
        return new CreatePaymentRequest(id, amount, currency, customerEmail, merchantCallbackUrl);
    }
}
