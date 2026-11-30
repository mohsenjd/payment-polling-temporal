package com.example.paymentpolling.deadletter;

import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Ops endpoints for notifications that gave up. Unauthenticated in this demo; put them behind auth in production. */
@RestController
@RequestMapping("/api/admin/dead-letters")
public class DeadLetterController {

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
    public ResponseEntity<Void> replay(@PathVariable UUID id) {
        service.replay(id);
        return ResponseEntity.accepted().build();
    }

    public record ResolveRequest(String note) {
    }

    @PostMapping("/{id}/resolve")
    public DeadLetter resolve(@PathVariable UUID id, @RequestBody(required = false) ResolveRequest body) {
        return service.resolve(id, body == null ? null : body.note());
    }
}
