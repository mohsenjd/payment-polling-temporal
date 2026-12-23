package com.example.paymentpolling.payment;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Tells the client what was wrong instead of a bare 4xx, as a problem detail (RFC 9457), e.g.
 * {@code {"status":400,"detail":"Request validation failed","errors":{"amount":"must have at most 2 decimal places in EUR"}}}.
 */
@RestControllerAdvice
class ApiErrorHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ProblemDetail invalid(MethodArgumentNotValidException e) {
        Map<String, String> errors = new LinkedHashMap<>();
        e.getBindingResult().getFieldErrors().forEach(fe ->
                errors.merge(fe.getField(), String.valueOf(fe.getDefaultMessage()), (a, b) -> a + "; " + b));
        e.getBindingResult().getGlobalErrors().forEach(ge ->
                errors.merge(ge.getObjectName(), String.valueOf(ge.getDefaultMessage()), (a, b) -> a + "; " + b));
        return validationFailed(errors);
    }

    @ExceptionHandler(PaymentController.InvalidIdempotencyKeyException.class)
    ProblemDetail invalidKey(PaymentController.InvalidIdempotencyKeyException e) {
        return validationFailed(Map.of(PaymentController.IDEMPOTENCY_KEY, e.getMessage()));
    }

    /** 422 as in the IETF Idempotency-Key draft: the key is fine, but it belongs to another request. */
    @ExceptionHandler(PaymentService.IdempotencyKeyReusedException.class)
    ProblemDetail keyReused(PaymentService.IdempotencyKeyReusedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT,
                e.getMessage() + ". Use a new key for a new payment.");
    }

    @ExceptionHandler(com.example.paymentpolling.refund.RefundService.InvalidRefundException.class)
    ProblemDetail invalidRefund(com.example.paymentpolling.refund.RefundService.InvalidRefundException e) {
        return validationFailed(e.errors());
    }

    @ExceptionHandler(com.example.paymentpolling.refund.RefundService.IdempotencyKeyReusedException.class)
    ProblemDetail refundKeyReused(com.example.paymentpolling.refund.RefundService.IdempotencyKeyReusedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, e.getMessage() + ". Use a new key for a new refund.");
    }

    @ExceptionHandler({com.example.paymentpolling.merchant.MerchantKeyService.UnknownMerchantException.class,
            com.example.paymentpolling.merchant.MerchantKeyService.UnknownKeyException.class})
    ProblemDetail unknownMerchantOrKey(RuntimeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(com.example.paymentpolling.merchant.MerchantKeyService.KeyConflictException.class)
    ProblemDetail keyConflict(RuntimeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    /** Include the reason (e.g. why a 409), which Spring Boot's default error body leaves out. */
    /** A query parameter of the wrong type, e.g. ?status=PAID or ?limit=ten. */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    ResponseEntity<ProblemDetail> typeMismatch(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid value for " + e.getName());
        return ResponseEntity.badRequest().body(problem);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ProblemDetail> status(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).headers(e.getHeaders()).body(e.getBody()); // e.g. Retry-After
    }

    private static ProblemDetail validationFailed(Map<String, String> errors) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Request validation failed");
        problem.setProperty("errors", errors);
        return problem;
    }
}
