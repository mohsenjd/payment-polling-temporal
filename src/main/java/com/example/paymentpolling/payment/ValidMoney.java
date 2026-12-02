package com.example.paymentpolling.payment;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The currency is a real ISO 4217 currency we can store, and the amount is exact in it: no more decimal
 * places than the currency has (JPY 0, EUR 2), so nothing is silently rounded. Errors are reported on the
 * {@code currency} or {@code amount} field.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = MoneyValidator.class)
public @interface ValidMoney {
    String message() default "invalid amount or currency";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};
}
