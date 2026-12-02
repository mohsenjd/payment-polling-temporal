package com.example.paymentpolling.payment;

import com.example.paymentpolling.notification.CallbackUrlPolicy;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.net.UnknownHostException;
import java.util.Optional;

/** Spring creates this through its validator factory, so the policy is injected. */
public class SafeCallbackUrlValidator implements ConstraintValidator<SafeCallbackUrl, String> {

    private final CallbackUrlPolicy policy;

    public SafeCallbackUrlValidator(CallbackUrlPolicy policy) {
        this.policy = policy;
    }

    @Override
    public boolean isValid(String url, ConstraintValidatorContext ctx) {
        if (url == null || url.isBlank()) {
            return true; // optional: the default callback is used
        }
        Optional<String> problem;
        try {
            problem = policy.problem(url);
        } catch (UnknownHostException e) {
            problem = Optional.of("host does not resolve");
        }
        if (problem.isEmpty()) {
            return true;
        }
        // Fixed policy text only: never put caller input into a message template (it is interpolated).
        ctx.disableDefaultConstraintViolation();
        ctx.buildConstraintViolationWithTemplate(problem.get()).addConstraintViolation();
        return false;
    }
}
