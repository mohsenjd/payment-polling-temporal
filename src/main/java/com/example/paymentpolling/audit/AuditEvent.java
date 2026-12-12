package com.example.paymentpolling.audit;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * One audited action. {@code merchantId} is whose payment, refund or key it concerned; {@code subjectId} names the
 * dead letter or API key where that is what was acted on. {@code details}: amounts, reasons, notes, grace periods.
 */
public record AuditEvent(UUID id, Instant occurredAt, Actor.Type actorType, String actor, AuditAction action,
                         String merchantId, UUID paymentId, UUID refundId, String subjectId, Map<String, Object> details) {

    /** An event to record; id and time are set when it is written. */
    public static Builder of(Actor actor, AuditAction action) {
        return new Builder(actor, action);
    }

    public static final class Builder {
        private final Actor actor;
        private final AuditAction action;
        private String merchantId;
        private UUID paymentId;
        private UUID refundId;
        private String subjectId;
        private final Map<String, Object> details = new LinkedHashMap<>();

        private Builder(Actor actor, AuditAction action) {
            this.actor = actor;
            this.action = action;
        }

        public Builder merchant(String merchantId) { this.merchantId = merchantId; return this; }
        public Builder payment(UUID paymentId) { this.paymentId = paymentId; return this; }
        public Builder refund(UUID refundId) { this.refundId = refundId; return this; }
        public Builder subject(Object subjectId) { this.subjectId = subjectId == null ? null : subjectId.toString(); return this; }

        /** Null values are left out. */
        public Builder detail(String key, Object value) {
            if (value != null) {
                details.put(key, value);
            }
            return this;
        }

        AuditEvent build(UUID id, Instant at) {
            return new AuditEvent(id, at, actor.type(), actor.name(), action, merchantId, paymentId, refundId, subjectId,
                    Map.copyOf(details));
        }

        Actor actor() {
            return actor;
        }
    }
}
