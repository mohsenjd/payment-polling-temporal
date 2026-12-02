package com.example.paymentpolling.payment;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A merchant callback URL the server may call; see {@link com.example.paymentpolling.notification.CallbackUrlPolicy}. Null or blank is valid. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = SafeCallbackUrlValidator.class)
public @interface SafeCallbackUrl {
    String message() default "is not an allowed callback URL";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};
}
