package com.example.paymentpolling.payment;

import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    private static final Logger audit = LoggerFactory.getLogger("audit");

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

    /** Null (no key) is fine; anything else must be 1 to 255 visible ASCII characters. */
    public static void requireValidIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey != null && !KEY_FORMAT.matcher(idempotencyKey).matches()) {
            throw new InvalidIdempotencyKeyException();
        }
    }

    /**
     * With an {@code Idempotency-Key} header, retrying the same request returns the same payment
     * (201 again, plus {@code Idempotent-Replayed: true}) instead of creating a second one. The key is
     * scoped to the merchant; reusing it for a different request is a 422.
     */
    @PostMapping
    public ResponseEntity<PaymentView> create(@Valid @RequestBody CreatePaymentRequest request,
                                              @RequestHeader(value = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
                                              Authentication caller) {
        requireValidIdempotencyKey(idempotencyKey);
        String merchantId = caller.getName(); // only merchants reach this (SecurityConfig)
        if (request.merchantId() != null && !request.merchantId().isBlank() && !request.merchantId().equals(merchantId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "merchantId does not match your API key");
        }
        var result = service.create(request.forMerchant(merchantId), idempotencyKey);
        Payment payment = result.payment();
        var response = ResponseEntity.created(URI.create("/api/payments/" + payment.getId()));
        if (result.replayed()) {
            response.header(IDEMPOTENT_REPLAYED, "true");
        }
        return response.body(PaymentView.of(payment, null));
    }

    /**
     * A merchant's payments, newest first, {@code limit} (1–100, default 20) per page. Pass {@code nextCursor} back as
     * {@code cursor} for the next page; it is null on the last one. Merchants list their own; ops (support) must name
     * the merchant with {@code merchantId}. {@code tracking} is always null here: fetch a payment for live progress.
     */
    @GetMapping
    public PaymentService.PaymentPage list(@RequestParam(required = false) PaymentStatus status,
                                           @RequestParam(defaultValue = "20") int limit,
                                           @RequestParam(required = false) String cursor,
                                           @RequestParam(required = false) String merchantId,
                                           Authentication caller) {
        if (limit < 1 || limit > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 100");
        }
        String merchant;
        if (isOps(caller)) {
            if (merchantId == null || merchantId.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Name the merchant: ?merchantId=...");
            }
            merchant = merchantId;
        } else {
            if (merchantId != null && !merchantId.equals(caller.getName())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "merchantId does not match your API key");
            }
            merchant = caller.getName();
        }
        return service.list(merchant, status, limit, cursor);
    }

    @GetMapping("/{id}")
    public ResponseEntity<PaymentView> get(@PathVariable UUID id, Authentication caller) {
        return ResponseEntity.of(service.find(id).filter(p -> mayAccess(caller, p.merchantId())));
    }

    /** Ops see every payment; a merchant only its own. Someone else's payment is a 404, so its existence doesn't leak. */
    private boolean mayAccess(Authentication caller, String merchantId) {
        return Callers.mayAccess(caller, merchantId);
    }

    private static boolean isOps(Authentication caller) {
        return Callers.isOps(caller);
    }

    /** Answer to check-now and cancel: the payment's status when we answered, and what happens next. */
    public record SignalResponse(PaymentStatus status, String message) {
    }

    /**
     * 202 when the workflow was asked to poll; 409 with the current status when there is nothing to poll
     * (already final, or tracking not started yet); 404 for an unknown payment.
     */
    @PostMapping("/{id}/check-now")
    public ResponseEntity<SignalResponse> checkNow(@PathVariable UUID id, Authentication caller) {
        if (service.merchantOf(id).filter(m -> mayAccess(caller, m)).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        var result = service.checkNow(id);
        return answer(result, "Checking with the provider now", "Payment is already final; nothing to check");
    }

    /**
     * Cancel a payment that hasn't settled. 202: the workflow asks the provider, which has the final word; GET the
     * payment for the outcome: CANCELED, or the status it had already settled at (then refund it instead). 409 when
     * it is already final (it can no longer be canceled) or tracking hasn't started yet; 404 for an unknown payment
     * or another merchant's. Merchants cancel their own payments; ops (support) may cancel any.
     */
    @PostMapping("/{id}/cancel")
    public ResponseEntity<SignalResponse> cancel(@PathVariable UUID id, Authentication caller) {
        if (service.merchantOf(id).filter(m -> mayAccess(caller, m)).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        String requestedBy = Callers.describe(caller);
        var result = service.cancel(id, requestedBy);
        if (result.outcome() == PaymentService.SignalResult.Outcome.SIGNALLED) {
            audit.info("{} asked to cancel payment {}", requestedBy, id);
        }
        return answer(result, "Cancellation requested; the provider has the final word. GET the payment for the outcome",
                "Payment is already final; it can no longer be canceled");
    }

    private static ResponseEntity<SignalResponse> answer(PaymentService.SignalResult result, String signalled, String alreadyFinal) {
        return switch (result.outcome()) {
            case SIGNALLED -> ResponseEntity.accepted().body(new SignalResponse(result.status(), signalled));
            case ALREADY_FINAL -> ResponseEntity.status(HttpStatus.CONFLICT).body(new SignalResponse(result.status(), alreadyFinal));
            case NOT_TRACKED -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new SignalResponse(result.status(), "Tracking has not started yet; it starts automatically shortly"));
            case UNKNOWN_PAYMENT -> ResponseEntity.notFound().build();
        };
    }
}
