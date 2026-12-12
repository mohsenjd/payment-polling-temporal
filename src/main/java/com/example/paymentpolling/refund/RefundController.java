package com.example.paymentpolling.refund;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.payment.Callers;
import com.example.paymentpolling.payment.PaymentController;
import com.example.paymentpolling.payment.PaymentService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Refunds of a payment. Merchants refund their own payments, ops (support) any; another merchant's payment is a 404.
 * Every refund request is recorded in the audit trail.
 */
@RestController
@RequestMapping("/api/payments/{paymentId}/refunds")
public class RefundController {


    private final RefundService refunds;
    private final PaymentService payments;

    public RefundController(RefundService refunds, PaymentService payments) {
        this.refunds = refunds;
        this.payments = payments;
    }

    /**
     * 201 with the refund, PENDING: its workflow sends it to the provider and polls until it settles; GET it for the
     * outcome. With an {@code Idempotency-Key}, a retried request returns the same refund
     * ({@code Idempotent-Replayed: true}). 409 if the payment isn't SUCCEEDED or nothing is left to refund; 422 if
     * the amount is more than what's left; 400 for an invalid amount.
     */
    @PostMapping
    public ResponseEntity<RefundView> create(@PathVariable UUID paymentId, @Valid @RequestBody(required = false) RefundRequest request,
                                             @RequestHeader(value = PaymentController.IDEMPOTENCY_KEY, required = false) String idempotencyKey,
                                             Authentication caller) {
        requireAccess(paymentId, caller);
        PaymentController.requireValidIdempotencyKey(idempotencyKey);
        var result = refunds.create(paymentId, request == null ? new RefundRequest(null, null) : request, idempotencyKey,
                Actor.of(caller));
        Refund refund = result.refund();
        var response = ResponseEntity.created(URI.create("/api/payments/" + paymentId + "/refunds/" + refund.getId()));
        if (result.replayed()) {
            response.header(PaymentController.IDEMPOTENT_REPLAYED, "true");
        }
        return response.body(RefundView.of(refund));
    }

    /** The payment's refunds, oldest first, with what was refunded, what is pending and what can still be refunded. */
    @GetMapping
    public RefundService.RefundSummary list(@PathVariable UUID paymentId, Authentication caller) {
        requireAccess(paymentId, caller);
        return refunds.summary(paymentId);
    }

    @GetMapping("/{refundId}")
    public ResponseEntity<RefundView> get(@PathVariable UUID paymentId, @PathVariable UUID refundId, Authentication caller) {
        requireAccess(paymentId, caller);
        return refunds.find(paymentId, refundId).map(RefundView::of).map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    private void requireAccess(UUID paymentId, Authentication caller) {
        if (payments.merchantOf(paymentId).filter(m -> Callers.mayAccess(caller, m)).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
