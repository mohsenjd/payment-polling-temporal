package com.example.paymentpolling.payment;

import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    private final PaymentService service;

    public PaymentController(PaymentService service) {
        this.service = service;
    }

    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String IDEMPOTENT_REPLAYED = "Idempotent-Replayed";
    private static final Pattern KEY_FORMAT = Pattern.compile("[\\x21-\\x7e]{1,255}"); // visible ASCII, no spaces

    /** The Idempotency-Key header is present but empty, too long, or not visible ASCII. */
    public static class InvalidIdempotencyKeyException extends RuntimeException {
        public InvalidIdempotencyKeyException() {
            super("must be 1 to 255 visible ASCII characters, e.g. a UUID");
        }
    }

    /**
     * With an {@code Idempotency-Key} header, retrying the same request returns the same payment
     * (201 again, plus {@code Idempotent-Replayed: true}) instead of creating a second one. The key is
     * scoped to the merchant; reusing it for a different request is a 422.
     */
    @PostMapping
    public ResponseEntity<PaymentView> create(@Valid @RequestBody CreatePaymentRequest request,
                                              @RequestHeader(value = IDEMPOTENCY_KEY, required = false) String idempotencyKey) {
        if (idempotencyKey != null && !KEY_FORMAT.matcher(idempotencyKey).matches()) {
            throw new InvalidIdempotencyKeyException();
        }
        var result = service.create(request, idempotencyKey);
        Payment payment = result.payment();
        var response = ResponseEntity.created(URI.create("/api/payments/" + payment.getId()));
        if (result.replayed()) {
            response.header(IDEMPOTENT_REPLAYED, "true");
        }
        return response.body(PaymentView.of(payment, null));
    }

    @GetMapping("/{id}")
    public ResponseEntity<PaymentView> get(@PathVariable UUID id) {
        return ResponseEntity.of(service.find(id));
    }

    public record CheckNowResponse(PaymentStatus status, String message) {
    }

    /**
     * 202 when the workflow was asked to poll; 409 with the current status when there is nothing to poll
     * (already final, or tracking not started yet); 404 for an unknown payment.
     */
    @PostMapping("/{id}/check-now")
    public ResponseEntity<CheckNowResponse> checkNow(@PathVariable UUID id) {
        var result = service.checkNow(id);
        return switch (result.outcome()) {
            case SIGNALLED -> ResponseEntity.accepted()
                    .body(new CheckNowResponse(result.status(), "Checking with the provider now"));
            case ALREADY_FINAL -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new CheckNowResponse(result.status(), "Payment is already final; nothing to check"));
            case NOT_TRACKED -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new CheckNowResponse(result.status(), "Tracking has not started yet; it starts automatically shortly"));
            case UNKNOWN_PAYMENT -> ResponseEntity.notFound().build();
        };
    }
}
