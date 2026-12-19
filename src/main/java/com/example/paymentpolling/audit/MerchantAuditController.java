package com.example.paymentpolling.audit;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * A merchant's own audit trail, by API key: who canceled or refunded its payments, what support decided about
 * them, and chargebacks (actor {@code "provider"}). The merchant comes from the key, never from a parameter. Ops-internal actions (API keys, dead letters) are
 * left out, and so are support's usernames and notes: support shows as {@code "support"}.
 */
@RestController
@RequestMapping("/api/audit")
public class MerchantAuditController {

    /** What a merchant may see: actions on its payments and refunds. */
    static final Set<AuditAction> VISIBLE = EnumSet.of(AuditAction.PAYMENT_CANCEL_REQUESTED, AuditAction.REFUND_REQUESTED,
            AuditAction.LATE_SUCCESS_ACCEPTED, AuditAction.RECONCILIATION_REFUNDED, AuditAction.RECONCILIATION_RESOLVED,
            AuditAction.CHARGEBACK_RECEIVED, AuditAction.WEBHOOK_URL_CHANGED, AuditAction.WEBHOOK_SECRET_CREATED,
            AuditAction.WEBHOOK_SECRET_RETIRED, AuditAction.WEBHOOK_REDELIVERED, AuditAction.WEBHOOK_CONTACT_CHANGED,
            AuditAction.WEBHOOK_ENDPOINT_PAUSED, AuditAction.WEBHOOK_ENDPOINT_RESUMED);

    /** Details a merchant may see; anything else (support's notes) stays internal. */
    private static final Set<String> VISIBLE_DETAILS = Set.of("amount", "currency", "reason", "url", "event", "delivered");

    static final String SUPPORT = "support";

    private final AuditTrail trail;

    public MerchantAuditController(AuditTrail trail) {
        this.trail = trail;
    }

    /** One event as the merchant sees it. {@code actor}: the merchant's own id, or "support". */
    public record Event(UUID id, Instant occurredAt, Actor.Type actorType, String actor, AuditAction action,
                        UUID paymentId, UUID refundId, Map<String, Object> details) {

        static Event of(AuditEvent e) {
            boolean ops = e.actorType() == Actor.Type.OPS;
            return new Event(e.id(), e.occurredAt(), e.actorType(), ops ? SUPPORT : e.actor(), e.action(), e.paymentId(),
                    e.refundId(), e.details().entrySet().stream().filter(d -> VISIBLE_DETAILS.contains(d.getKey()))
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue)));
        }
    }

    public record Page(List<Event> items, String nextCursor) {
    }

    /**
     * Newest first, {@code limit} (1–100, default 50) per page; pass {@code nextCursor} back as {@code cursor}.
     * Optional filters combine: paymentId, action, and a time range [from, to). Another merchant's payment id gives
     * an empty page, like an unknown one.
     */
    @GetMapping
    public Page list(@RequestParam(required = false) UUID paymentId,
                     @RequestParam(required = false) AuditAction action,
                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
                     @RequestParam(defaultValue = "50") int limit,
                     @RequestParam(required = false) String cursor,
                     Authentication merchant) {
        if (limit < 1 || limit > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 100");
        }
        if (action != null && !VISIBLE.contains(action)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action must be one of "
                    + VISIBLE.stream().map(Enum::name).sorted().collect(Collectors.joining(", ")));
        }
        var page = trail.find(new AuditTrail.Query(merchant.getName(), paymentId, null, action, from, to, VISIBLE),
                limit, cursor);
        return new Page(page.items().stream().map(Event::of).toList(), page.nextCursor());
    }
}
