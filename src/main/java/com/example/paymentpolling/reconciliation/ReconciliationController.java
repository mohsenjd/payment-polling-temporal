package com.example.paymentpolling.reconciliation;

import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Ops endpoints for expired payments, keyed by payment id. Require the ops account (HTTP Basic, see SecurityConfig);
 * every decision is logged to the {@code audit} logger with who made it. accept/resolve answer 202: the waiting workflow applies the decision a moment later.
 */
@RestController
@RequestMapping("/api/admin/reconciliations")
public class ReconciliationController {

    private static final Logger audit = LoggerFactory.getLogger("audit");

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
    public ResponseEntity<Void> accept(@PathVariable UUID paymentId, Principal user) {
        service.accept(paymentId);
        audit.info("{} accepted the late success of payment {}", user.getName(), paymentId);
        return ResponseEntity.accepted().build();
    }

    public record ResolveRequest(String note) {
    }

    @PostMapping("/{paymentId}/resolve")
    public ResponseEntity<Void> resolve(@PathVariable UUID paymentId, @RequestBody(required = false) ResolveRequest body,
                                        Principal user) {
        service.resolve(paymentId, body == null ? null : body.note());
        audit.info("{} resolved the reconciliation of payment {}: {}", user.getName(), paymentId, body.note().strip());
        return ResponseEntity.accepted().build();
    }
}
