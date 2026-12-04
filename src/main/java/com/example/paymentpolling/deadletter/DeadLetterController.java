package com.example.paymentpolling.deadletter;

import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Ops endpoints for notifications that gave up. Require the ops account (HTTP Basic, see SecurityConfig); every
 * replay and resolution is logged to the {@code audit} logger with who did it.
 */
@RestController
@RequestMapping("/api/admin/dead-letters")
public class DeadLetterController {

    private static final Logger audit = LoggerFactory.getLogger("audit");

    private final DeadLetterService service;

    public DeadLetterController(DeadLetterService service) {
        this.service = service;
    }

    @GetMapping
    public List<DeadLetter> list(@RequestParam(required = false) DeadLetterStatus status) {
        return service.list(status);
    }

    @GetMapping("/{id}")
    public DeadLetter get(@PathVariable UUID id) {
        return service.get(id);
    }

    @PostMapping("/{id}/replay")
    public ResponseEntity<Void> replay(@PathVariable UUID id, Principal user) {
        service.replay(id);
        audit.info("{} started a replay of dead letter {}", user.getName(), id);
        return ResponseEntity.accepted().build();
    }

    public record ResolveRequest(String note) {
    }

    @PostMapping("/{id}/resolve")
    public DeadLetter resolve(@PathVariable UUID id, @RequestBody(required = false) ResolveRequest body, Principal user) {
        DeadLetter resolved = service.resolve(id, body == null ? null : body.note());
        audit.info("{} resolved dead letter {}: {}", user.getName(), id, resolved.getResolutionNote());
        return resolved;
    }
}
