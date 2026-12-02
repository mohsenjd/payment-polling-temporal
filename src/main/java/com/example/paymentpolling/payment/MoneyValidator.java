package com.example.paymentpolling.payment;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.math.BigDecimal;
import java.util.Currency;
import java.util.Locale;

public class MoneyValidator implements ConstraintValidator<ValidMoney, CreatePaymentRequest> {

    /** payments.amount is numeric(19, 2): 17 digits before the point, 2 after. */
    static final int STORED_FRACTION_DIGITS = 2;
    static final int STORED_INTEGER_DIGITS = 17;

    @Override
    public boolean isValid(CreatePaymentRequest req, ConstraintValidatorContext ctx) {
        if (req == null || req.amount() == null || req.currency() == null || req.currency().isBlank()) {
            return true; // @NotNull / @NotBlank report these
        }
        Currency currency;
        try {
            currency = Currency.getInstance(req.currency().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fail(ctx, "currency", "must be an ISO 4217 currency code, e.g. EUR");
        }
        int digits = currency.getDefaultFractionDigits();
        if (digits < 0) { // XAU, XDR, XXX, ...: not something a card payment is made in
            return fail(ctx, "currency", "is not a currency payments can be made in");
        }
        if (digits > STORED_FRACTION_DIGITS) { // BHD, KWD, JOD, OMR, TND, ...
            return fail(ctx, "currency", "is not supported yet (it uses 3 decimal places)");
        }

        BigDecimal amount = req.amount().stripTrailingZeros(); // 100.00 JPY is a whole number, 100.50 is not
        int scale = Math.max(0, amount.scale());
        if (scale > digits) {
            return fail(ctx, "amount", digits == 0
                    ? "must be a whole number in " + currency.getCurrencyCode()
                    : "must have at most " + digits + " decimal places in " + currency.getCurrencyCode());
        }
        if (amount.precision() - amount.scale() > STORED_INTEGER_DIGITS) {
            return fail(ctx, "amount", "is too large");
        }
        return true;
    }

    private static boolean fail(ConstraintValidatorContext ctx, String field, String message) {
        // Messages are fixed text plus a validated ISO code, never raw caller input (templates are interpolated).
        ctx.disableDefaultConstraintViolation();
        ctx.buildConstraintViolationWithTemplate(message).addPropertyNode(field).addConstraintViolation();
        return false;
    }
}
