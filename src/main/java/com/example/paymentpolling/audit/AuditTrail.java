package com.example.paymentpolling.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/**
 * The audit trail: an append-only table, written in the transaction of the action it records, so a rolled-back
 * action leaves no event and a committed one always has one. Each event also goes to the {@code audit} log, once the
 * transaction has committed.
 */
@Component
public class AuditTrail {

    private static final Logger log = LoggerFactory.getLogger("audit");
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public AuditTrail(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Must run inside the action's transaction (MANDATORY: fails loudly otherwise, rather than record on its own). */
    @Transactional(propagation = Propagation.MANDATORY)
    public AuditEvent record(AuditEvent.Builder builder) {
        AuditEvent e = builder.build(UUID.randomUUID(), Instant.now());
        jdbc.sql("""
                        insert into audit_events (id, occurred_at, actor_type, actor, action, merchant_id, payment_id,
                                                  refund_id, subject_id, details)
                        values (?, ?, ?, ?, ?, ?, ?, ?, ?, cast(? as jsonb))""")
                .params(e.id(), Timestamp.from(e.occurredAt()), e.actorType().name(), e.actor(), e.action().name(),
                        e.merchantId(), e.paymentId(), e.refundId(), e.subjectId(), toJson(e.details()))
                .update();
        String line = describe(builder.actor(), e);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                log.info(line);
            }
        });
        return e;
    }

    public record Page(List<AuditEvent> items, String nextCursor) {
    }

    /**
     * Filters are optional and combined with AND; newest first. {@code actions}, when not null, limits the result to
     * those actions (what a merchant may see), on top of {@code action}.
     */
    public record Query(String merchantId, UUID paymentId, String actor, AuditAction action, Instant from, Instant to,
                        Set<AuditAction> actions) {

        public Query(String merchantId, UUID paymentId, String actor, AuditAction action, Instant from, Instant to) {
            this(merchantId, paymentId, actor, action, from, to, null);
        }
    }

    public Page find(Query q, int limit, String cursor) {
        var where = new ArrayList<String>();
        var params = new ArrayList<Object>();
        if (q.merchantId() != null) { where.add("merchant_id = ?"); params.add(q.merchantId()); }
        if (q.paymentId() != null) { where.add("payment_id = ?"); params.add(q.paymentId()); }
        if (q.actor() != null) { where.add("actor = ?"); params.add(q.actor()); }
        if (q.action() != null) { where.add("action = ?"); params.add(q.action().name()); }
        if (q.actions() != null) {
            where.add("action in (" + String.join(", ", Collections.nCopies(q.actions().size(), "?")) + ")");
            q.actions().stream().map(AuditAction::name).sorted().forEach(params::add);
        }
        if (q.from() != null) { where.add("occurred_at >= ?"); params.add(Timestamp.from(q.from())); }
        if (q.to() != null) { where.add("occurred_at < ?"); params.add(Timestamp.from(q.to())); }
        if (cursor != null) {
            Cursor c = Cursor.decode(cursor);
            where.add("(occurred_at, id) < (?, ?)");
            params.add(Timestamp.from(c.at()));
            params.add(c.id());
        }
        params.add(limit + 1);
        String sql = "select * from audit_events" + (where.isEmpty() ? "" : " where " + String.join(" and ", where))
                + " order by occurred_at desc, id desc limit ?";
        List<AuditEvent> rows = jdbc.sql(sql).params(params).query(this::map).list();
        boolean more = rows.size() > limit;
        List<AuditEvent> page = more ? rows.subList(0, limit) : rows;
        AuditEvent last = more ? page.get(page.size() - 1) : null;
        return new Page(List.copyOf(page), last == null ? null : new Cursor(last.occurredAt(), last.id()).encode());
    }

    record Cursor(Instant at, UUID id) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((at + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String cursor) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", 2);
                return new Cursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
            } catch (RuntimeException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid cursor: pass back nextCursor unchanged");
            }
        }
    }

    /** The log line: "ops user ops REFUND_REQUESTED merchant=m_123 payment=… refund=… {amount=10.00, …}". */
    private static String describe(Actor actor, AuditEvent e) {
        var parts = new ArrayList<String>();
        parts.add(actor.describe());
        parts.add(e.action().name());
        if (e.merchantId() != null) parts.add("merchant=" + e.merchantId());
        if (e.paymentId() != null) parts.add("payment=" + e.paymentId());
        if (e.refundId() != null) parts.add("refund=" + e.refundId());
        if (e.subjectId() != null) parts.add("subject=" + e.subjectId());
        if (!e.details().isEmpty()) {
            parts.add(e.details().entrySet().stream().map(d -> d.getKey() + "=" + d.getValue())
                    .collect(Collectors.joining(", ", "{", "}")));
        }
        return String.join(" ", parts);
    }

    private String toJson(Map<String, Object> details) {
        try {
            return json.writeValueAsString(details);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Audit details must be JSON-serializable", e);
        }
    }

    private AuditEvent map(ResultSet rs, int row) throws SQLException {
        try {
            return new AuditEvent(rs.getObject("id", UUID.class), rs.getTimestamp("occurred_at").toInstant(),
                    Actor.Type.valueOf(rs.getString("actor_type")), rs.getString("actor"),
                    AuditAction.valueOf(rs.getString("action")), rs.getString("merchant_id"),
                    rs.getObject("payment_id", UUID.class), rs.getObject("refund_id", UUID.class),
                    rs.getString("subject_id"), json.readValue(rs.getString("details"), MAP));
        } catch (JsonProcessingException e) {
            throw new SQLException("Unreadable audit details for event " + rs.getString("id"), e);
        }
    }
}
