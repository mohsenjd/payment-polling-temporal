package com.example.paymentpolling.audit;

import java.time.Instant;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The audit trail, for ops: who did what, newest first, {@code limit} (1–200, default 50) per page; pass
 * {@code nextCursor} back as {@code cursor}. Filters are optional and combine: merchantId, paymentId, actor (ops
 * username or merchant id), action, and a time range [from, to).
 */
@RestController
@RequestMapping("/api/admin/audit")
public class AuditController {

    private final AuditTrail trail;

    public AuditController(AuditTrail trail) {
        this.trail = trail;
    }

    @GetMapping
    public AuditTrail.Page list(@RequestParam(required = false) String merchantId,
                                @RequestParam(required = false) UUID paymentId,
                                @RequestParam(required = false) String actor,
                                @RequestParam(required = false) AuditAction action,
                                @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
                                @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
                                @RequestParam(defaultValue = "50") int limit,
                                @RequestParam(required = false) String cursor) {
        if (limit < 1 || limit > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 200");
        }
        return trail.find(new AuditTrail.Query(merchantId, paymentId, actor, action, from, to), limit, cursor);
    }
}
