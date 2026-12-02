package com.example.paymentpolling.reconciliation;

import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Ops endpoints for expired payments, keyed by payment id. Unauthenticated in this demo; put them behind auth
 * in production. accept/resolve answer 202: the waiting workflow applies the decision a moment later.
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
    public ResponseEntity<Void> accept(@PathVariable UUID paymentId) {
        service.accept(paymentId);
        return ResponseEntity.accepted().build();
    }

    public record ResolveRequest(String note) {
    }

    @PostMapping("/{paymentId}/resolve")
    public ResponseEntity<Void> resolve(@PathVariable UUID paymentId, @RequestBody(required = false) ResolveRequest body) {
        service.resolve(paymentId, body == null ? null : body.note());
        return ResponseEntity.accepted().build();
    }
}
