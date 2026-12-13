package com.example.paymentpolling.settlement;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.chargeback.ChargebackStore;
import com.example.paymentpolling.workflow.SettlementResult;
import java.time.Instant;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Checks a day's settlement report (already stored) against our payments and refunds, in both directions: every line
 * should match a record of ours, and every payment and refund we finalized as SUCCEEDED that day should be on the
 * report (or the day before's, for one the provider settled just before midnight).
 *
 * <p>Not a discrepancy: a line whose payment or refund we are still tracking (PENDING here), or an EXPIRED payment
 * whose reconciliation is still finding out or has already been decided: those are counted as pending or matched.
 */
@Component
public class SettlementMatcher {

    private static final Logger log = LoggerFactory.getLogger(SettlementMatcher.class);

    /** EXPIRED payments in these reconciliation states are handled there, not here. */
    private static final Set<String> RECONCILIATION_OPEN = Set.of("CHECKING", "NEEDS_ACTION", "REFUNDING");
    private static final Set<String> RECONCILIATION_DECIDED = Set.of("ACCEPTED", "RESOLVED", "REFUNDED");

    private final JdbcClient jdbc;
    private final SettlementStore store;
    private final SettlementMetrics metrics;
    private final ChargebackStore chargebacks;
    private final AuditTrail audit;

    public SettlementMatcher(JdbcClient jdbc, SettlementStore store, SettlementMetrics metrics, ChargebackStore chargebacks,
                             AuditTrail audit) {
        this.jdbc = jdbc;
        this.store = store;
        this.metrics = metrics;
        this.chargebacks = chargebacks;
        this.audit = audit;
    }

    private record Line(String type, String reference, String clientReference, BigDecimal amount, String currency,
                        Instant settledAt, UUID paymentId, String paymentMerchant, String paymentStatus, BigDecimal paymentAmount,
                        String paymentCurrency, String reconciliation, UUID refundId, UUID refundPaymentId,
                        String refundMerchant, String refundStatus, BigDecimal refundAmount, String refundCurrency) {
    }

    private final class Tally {
        final LocalDate date;
        final UUID runId;
        int lines, matched, pending, discrepancies, newlyFound;

        Tally(LocalDate date, UUID runId) {
            this.date = date;
            this.runId = runId;
        }

        void found(DiscrepancyKind kind, String reference, UUID paymentId, UUID refundId, String merchantId, String ours,
                   String theirs, BigDecimal amount, String currency) {
            discrepancies++;
            if (store.upsertDiscrepancy(date, kind, reference, paymentId, refundId, merchantId, ours, theirs, amount,
                    currency, runId)) {
                newlyFound++;
                metrics.found(kind);
                log.warn("Settlement {}: {} {} (ours: {}; provider: {})", date, kind, reference, ours, theirs);
            }
        }
    }

    public SettlementResult match(LocalDate date, UUID runId) {
        Tally t = new Tally(date, runId);
        for (Line l : lines(date)) {
            t.lines++;
            switch (l.type()) {
                case "PAYMENT" -> payment(t, l);
                case "REFUND" -> refund(t, l);
                default -> chargeback(t, l);
            }
        }
        missingPayments(t);
        missingRefunds(t);
        int cleared = store.clearNotSeen(date, runId);
        return new SettlementResult(t.lines, t.matched, t.pending, t.discrepancies, t.newlyFound, cleared);
    }

    private void payment(Tally t, Line l) {
        String theirs = "settled " + money(l.amount(), l.currency()) + " (" + l.reference() + ")";
        if (l.paymentId() == null) {
            t.found(DiscrepancyKind.UNKNOWN_PAYMENT, l.reference(), null, null, null, "no payment " + l.clientReference(),
                    theirs, l.amount(), l.currency());
            return;
        }
        switch (l.paymentStatus()) {
            case "PENDING" -> t.pending++; // still tracking it: a re-run checks again
            case "SUCCEEDED" -> {
                if (sameMoney(l.amount(), l.currency(), l.paymentAmount(), l.paymentCurrency())) {
                    t.matched++;
                } else {
                    t.found(DiscrepancyKind.AMOUNT_MISMATCH, l.reference(), l.paymentId(), null, l.paymentMerchant(),
                            "SUCCEEDED " + money(l.paymentAmount(), l.paymentCurrency()), theirs, l.amount(), l.currency());
                }
            }
            default -> {
                if ("EXPIRED".equals(l.paymentStatus()) && (l.reconciliation() == null || RECONCILIATION_OPEN.contains(l.reconciliation()))) {
                    t.pending++; // reconciliation is finding out (or about to start)
                } else if ("EXPIRED".equals(l.paymentStatus()) && RECONCILIATION_DECIDED.contains(l.reconciliation())) {
                    t.matched++; // a person already decided what to do about the late settlement
                } else {
                    t.found(DiscrepancyKind.PAID_NOT_SUCCEEDED, l.reference(), l.paymentId(), null, l.paymentMerchant(),
                            l.paymentStatus() + (l.reconciliation() == null ? "" : ", reconciliation " + l.reconciliation())
                                    + " " + money(l.paymentAmount(), l.paymentCurrency()),
                            theirs, l.amount(), l.currency());
                }
            }
        }
    }

    private void refund(Tally t, Line l) {
        String theirs = "refund settled " + money(l.amount(), l.currency()) + " (" + l.reference() + ")";
        if (l.refundId() == null) {
            t.found(DiscrepancyKind.UNKNOWN_REFUND, l.reference(), null, null, null, "no refund " + l.clientReference(),
                    theirs, l.amount(), l.currency());
            return;
        }
        switch (l.refundStatus()) {
            case "PENDING" -> t.pending++;
            case "SUCCEEDED" -> {
                if (sameMoney(l.amount(), l.currency(), l.refundAmount(), l.refundCurrency())) {
                    t.matched++;
                } else {
                    t.found(DiscrepancyKind.AMOUNT_MISMATCH, l.reference(), l.refundPaymentId(), l.refundId(), l.refundMerchant(),
                            "refund SUCCEEDED " + money(l.refundAmount(), l.refundCurrency()), theirs, l.amount(), l.currency());
                }
            }
            default -> t.found(DiscrepancyKind.REFUND_NOT_SUCCEEDED, l.reference(), l.refundPaymentId(), l.refundId(),
                    l.refundMerchant(), "refund " + l.refundStatus() + " " + money(l.refundAmount(), l.refundCurrency()),
                    theirs, l.amount(), l.currency());
        }
    }

    /**
     * Always for a person: the merchant has lost the money, and may want to dispute it. One on a payment of ours is
     * also recorded against the payment, once, which blocks refunds of it and tells the customer and the merchant
     * (after the run: {@code ChargebackNotifier}).
     */
    private void chargeback(Tally t, Line l) {
        if (l.paymentId() != null) {
            chargebacks.record(l.paymentId(), l.paymentMerchant(), l.reference(), l.amount(), l.currency(), l.settledAt())
                    .ifPresent(c -> audit.record(AuditEvent.of(Actor.PROVIDER, AuditAction.CHARGEBACK_RECEIVED)
                            .merchant(c.merchantId()).payment(c.paymentId()).subject(c.id())
                            .detail("amount", c.amount().toPlainString()).detail("currency", c.currency())
                            .detail("reference", c.reference()).detail("chargedBackAt", c.chargedBackAt().toString())));
        }
        String ours = l.paymentId() == null ? "no payment " + l.clientReference()
                : l.paymentStatus() + " " + money(l.paymentAmount(), l.paymentCurrency());
        t.found(DiscrepancyKind.CHARGEBACK, l.reference(), l.paymentId(), null, l.paymentMerchant(), ours,
                "chargeback " + money(l.amount(), l.currency()) + " (" + l.reference() + ")", l.amount(), l.currency());
    }

    /**
     * Payments we finalized as SUCCEEDED that day with no settled line on any report we have (the day's or the day
     * before's at least). Late successes accepted by ops are left out: the provider settled those on an earlier day.
     */
    private void missingPayments(Tally t) {
        jdbc.sql("""
                        select p.id, p.merchant_id, p.amount, p.currency, p.finalized_at from payments p
                         where p.status = 'SUCCEEDED' and p.finalized_at >= ? and p.finalized_at < ?
                           and coalesce(p.finalized_by, '') not like 'reconcile-%'
                           and not exists (select 1 from settlement_lines l
                                            where l.type = 'PAYMENT' and l.client_reference = p.id::text)""")
                .params(start(t.date), start(t.date.plusDays(1)))
                .query((rs, row) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    BigDecimal amount = rs.getBigDecimal("amount");
                    String currency = rs.getString("currency");
                    t.found(DiscrepancyKind.PAYMENT_MISSING_FROM_REPORT, id.toString(), id, null, rs.getString("merchant_id"),
                            "SUCCEEDED " + money(amount, currency) + " at " + rs.getTimestamp("finalized_at").toInstant(),
                            "not settled on the report for " + t.date.minusDays(1) + " or " + t.date, amount, currency);
                    return id;
                })
                .list();
    }

    private void missingRefunds(Tally t) {
        jdbc.sql("""
                        select r.id, r.payment_id, r.merchant_id, r.amount, r.currency, r.finalized_at from refunds r
                         where r.status = 'SUCCEEDED' and r.finalized_at >= ? and r.finalized_at < ?
                           and not exists (select 1 from settlement_lines l
                                            where l.type = 'REFUND' and l.client_reference = r.id::text)""")
                .params(start(t.date), start(t.date.plusDays(1)))
                .query((rs, row) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    BigDecimal amount = rs.getBigDecimal("amount");
                    String currency = rs.getString("currency");
                    t.found(DiscrepancyKind.REFUND_MISSING_FROM_REPORT, id.toString(), rs.getObject("payment_id", UUID.class),
                            id, rs.getString("merchant_id"),
                            "refund SUCCEEDED " + money(amount, currency) + " at " + rs.getTimestamp("finalized_at").toInstant(),
                            "not settled on the report for " + t.date.minusDays(1) + " or " + t.date, amount, currency);
                    return id;
                })
                .list();
    }

    /** The day's lines, each with the payment or refund it names (if we have one) in one query. */
    private java.util.List<Line> lines(LocalDate date) {
        return jdbc.sql("""
                        select l.type, l.reference, l.client_reference, l.amount, l.currency, l.settled_at,
                               p.id as p_id, p.merchant_id as p_merchant, p.status as p_status, p.amount as p_amount,
                               p.currency as p_currency, rc.status as rec_status,
                               r.id as r_id, r.payment_id as r_payment, r.merchant_id as r_merchant, r.status as r_status,
                               r.amount as r_amount, r.currency as r_currency
                          from settlement_lines l
                          left join payments p on l.type in ('PAYMENT', 'CHARGEBACK') and p.id = (case
                                when l.client_reference ~ '^[0-9a-fA-F-]{36}$' then l.client_reference::uuid end)
                          left join reconciliations rc on rc.payment_id = p.id
                          left join refunds r on l.type = 'REFUND' and r.id = (case
                                when l.client_reference ~ '^[0-9a-fA-F-]{36}$' then l.client_reference::uuid end)
                         where l.settlement_date = ?
                         order by l.settled_at, l.type, l.reference""")
                .param(date)
                .query((rs, row) -> new Line(rs.getString("type"), rs.getString("reference"), rs.getString("client_reference"),
                        rs.getBigDecimal("amount"), trim(rs.getString("currency")), rs.getTimestamp("settled_at").toInstant(),
                        rs.getObject("p_id", UUID.class),
                        rs.getString("p_merchant"), rs.getString("p_status"), rs.getBigDecimal("p_amount"),
                        trim(rs.getString("p_currency")), rs.getString("rec_status"), rs.getObject("r_id", UUID.class),
                        rs.getObject("r_payment", UUID.class), rs.getString("r_merchant"), rs.getString("r_status"),
                        rs.getBigDecimal("r_amount"), trim(rs.getString("r_currency"))))
                .list();
    }

    private static Timestamp start(LocalDate d) {
        return Timestamp.from(d.atStartOfDay(ZoneOffset.UTC).toInstant());
    }

    private static boolean sameMoney(BigDecimal a, String ca, BigDecimal b, String cb) {
        return a.compareTo(b) == 0 && ca.equalsIgnoreCase(cb);
    }

    private static String money(BigDecimal amount, String currency) {
        return amount.toPlainString() + " " + currency;
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }
}
