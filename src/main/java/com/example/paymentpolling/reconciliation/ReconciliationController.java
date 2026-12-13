package com.example.paymentpolling.reconciliation;

import org.springframework.security.core.Authentication;
import com.example.paymentpolling.audit.Actor;
import java.util.List;
import java.util.UUID;
import com.example.paymentpolling.refund.RefundView;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Ops endpoints for expired payments, keyed by payment id. Require the ops account (HTTP Basic, see SecurityConfig);
 * every decision is recorded in the audit trail (and the {@code audit} log) with who made it. accept/resolve/refund answer
 * 202: the waiting workflow applies the decision a moment later.
 */
@RestController
@RequestMapping("/api/admin/reconciliations")
public class ReconciliationController {


    private final ReconciliationService service;

    public ReconciliationController(ReconciliationService service) {
        this.service = service;
    }

    @GetMapping
    public List<Reconciliation> list(@RequestParam(required = false) ReconciliationStatus status) {
        return service.list(status);
    }

    @GetMapping("/{paymentId}")
    public Reconciliation get(@PathVariable UUID paymentId) {
        return service.get(paymentId);
    }

    @PostMapping("/{paymentId}/accept")
    public ResponseEntity<Void> accept(@PathVariable UUID paymentId, Authentication user) {
        service.accept(paymentId, Actor.of(user));
        return ResponseEntity.accepted().build();
    }

    public record ResolveRequest(String note) {
    }

    @PostMapping("/{paymentId}/resolve")
    public ResponseEntity<Void> resolve(@PathVariable UUID paymentId, @RequestBody(required = false) ResolveRequest body,
                                        Authentication user) {
        service.resolve(paymentId, body == null ? null : body.note(), Actor.of(user));
        return ResponseEntity.accepted().build();
    }

    public record RefundDecision(String note) {
    }

    /**
     * 202 with the refund (PENDING), and its location under the payment. The case is REFUNDING until the refund
     * settles, then REFUNDED; if the refund fails it is NEEDS_ACTION again. A retry returns the same refund with
     * {@code Idempotent-Replayed: true}.
     */
    @PostMapping("/{paymentId}/refund")
    public ResponseEntity<RefundView> refund(@PathVariable UUID paymentId, @RequestBody(required = false) RefundDecision body,
                                             Authentication user) {
        var result = service.refund(paymentId, body == null ? null : body.note(), Actor.of(user));
        var response = ResponseEntity.accepted()
                .location(URI.create("/api/payments/" + paymentId + "/refunds/" + result.refund().getId()));
        if (result.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(RefundView.of(result.refund()));
    }
}
