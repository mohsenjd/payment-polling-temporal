package com.example.paymentpolling.psp;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Where the fake provider keeps its payments: a Postgres table, so they survive an app restart
 * (a real provider doesn't forget payments when our app restarts).
 */
@Component
class FakePspStore {

    record FakePayment(String reference, String clientReference, BigDecimal amount, String currency,
                       Instant createdAt, Instant settlesAt, PspStatus finalStatus, boolean lost) {

        boolean settled(Instant now) {
            return finalStatus != null && !now.isBefore(settlesAt);
        }

        /** When the status last changed, as the changes feed reports it. */
        Instant updatedAt(Instant now) {
            return settled(now) ? settlesAt : createdAt;
        }
    }

    private static final String COLUMNS =
            "reference, client_reference, amount, currency, created_at, settles_at, final_status, lost";

    private final JdbcClient jdbc;

    FakePspStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Stores {@code candidate} unless a payment with this idempotency key exists; returns whichever is stored. */
    FakePayment createIfAbsent(String idempotencyKey, FakePayment candidate) {
        jdbc.sql("insert into fake_psp_payments (" + COLUMNS + ", idempotency_key) "
                        + "values (:ref, :client, :amount, :currency, :created, :settles, :status, :lost, :key) "
                        + "on conflict (idempotency_key) do nothing")
                .param("ref", candidate.reference())
                .param("client", candidate.clientReference())
                .param("amount", candidate.amount())
                .param("currency", candidate.currency())
                .param("created", Timestamp.from(candidate.createdAt()))
                .param("settles", Timestamp.from(candidate.settlesAt()))
                .param("status", candidate.finalStatus() == null ? null : candidate.finalStatus().name())
                .param("lost", candidate.lost())
                .param("key", idempotencyKey)
                .update();
        return jdbc.sql("select " + COLUMNS + " from fake_psp_payments where idempotency_key = ?")
                .param(idempotencyKey).query(FakePspStore::map).single();
    }

    /**
     * Cancels a payment that hasn't settled yet, atomically: it then settles as CANCELED right now (so it also shows
     * up in the changes feed). Returns false if it had already settled, is unknown, or is lost.
     */
    boolean cancelIfUnsettled(String reference, Instant now) {
        return jdbc.sql("update fake_psp_payments set final_status = 'CANCELED', settles_at = :now "
                        + "where reference = :ref and not lost and (final_status is null or settles_at > :now)")
                .param("now", Timestamp.from(now))
                .param("ref", reference)
                .update() == 1;
    }

    record FakeRefund(String reference, String paymentReference, BigDecimal amount, String currency, Instant createdAt,
                      Instant settlesAt, PspRefundStatus finalStatus, String declineReason) {

        PspRefundStatus status(Instant now) {
            return now.isBefore(settlesAt) ? PspRefundStatus.PENDING : finalStatus;
        }
    }

    private static final String REFUND_COLUMNS =
            "reference, payment_reference, amount, currency, created_at, settles_at, final_status, decline_reason";

    /** Stores {@code candidate} unless a refund with this idempotency key exists; returns whichever is stored. */
    FakeRefund createRefundIfAbsent(String idempotencyKey, FakeRefund candidate) {
        jdbc.sql("insert into fake_psp_refunds (" + REFUND_COLUMNS + ", idempotency_key) "
                        + "values (:ref, :payment, :amount, :currency, :created, :settles, :status, :reason, :key) "
                        + "on conflict (idempotency_key) do nothing")
                .param("ref", candidate.reference())
                .param("payment", candidate.paymentReference())
                .param("amount", candidate.amount())
                .param("currency", candidate.currency())
                .param("created", Timestamp.from(candidate.createdAt()))
                .param("settles", Timestamp.from(candidate.settlesAt()))
                .param("status", candidate.finalStatus().name())
                .param("reason", candidate.declineReason())
                .param("key", idempotencyKey)
                .update();
        return refundByKey(idempotencyKey).orElseThrow();
    }

    Optional<FakeRefund> refundByKey(String idempotencyKey) {
        return jdbc.sql("select " + REFUND_COLUMNS + " from fake_psp_refunds where idempotency_key = ?")
                .param(idempotencyKey).query(FakePspStore::mapRefund).optional();
    }

    Optional<FakeRefund> refundByReference(String reference) {
        return jdbc.sql("select " + REFUND_COLUMNS + " from fake_psp_refunds where reference = ?")
                .param(reference).query(FakePspStore::mapRefund).optional();
    }

    /** What a payment's refunds add up to, failed ones excluded (no money moved). */
    BigDecimal refundedTotal(String paymentReference) {
        return jdbc.sql("select coalesce(sum(amount), 0) from fake_psp_refunds where payment_reference = ? and final_status <> 'FAILED'")
                .param(paymentReference).query(BigDecimal.class).single();
    }

    private static FakeRefund mapRefund(ResultSet rs, int row) throws SQLException {
        return new FakeRefund(rs.getString("reference"), rs.getString("payment_reference"), rs.getBigDecimal("amount"),
                rs.getString("currency"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("settles_at").toInstant(),
                PspRefundStatus.valueOf(rs.getString("final_status")), rs.getString("decline_reason"));
    }

    Optional<FakePayment> byReference(String reference) {
        return jdbc.sql("select " + COLUMNS + " from fake_psp_payments where reference = ?")
                .param(reference).query(FakePspStore::map).optional();
    }

    Optional<FakePayment> byClientReference(String clientReference) {
        return jdbc.sql("select " + COLUMNS + " from fake_psp_payments where client_reference = ? and not lost limit 1")
                .param(clientReference).query(FakePspStore::map).optional();
    }

    /** Payments whose status may have changed at or after {@code since} (created or settling then); caller refines. */
    List<FakePayment> changedSince(Instant since) {
        Timestamp t = Timestamp.from(since);
        return jdbc.sql("select " + COLUMNS + " from fake_psp_payments "
                        + "where not lost and (created_at >= :t or (final_status is not null and settles_at >= :t))")
                .param("t", t).query(FakePspStore::map).list();
    }

    /**
     * The settlement report's lines for [from, to), up to {@code now}: settled payments (one ending in .95 settles
     * 0.50 short), settled refunds, and a chargeback {@code chargebackAfter} after each settled payment ending in .96.
     * Payments the provider "lost" (.97) aren't in it: it doesn't know them.
     */
    List<PspSettlementLine> settledBetween(Instant from, Instant to, Instant now, Duration chargebackAfter) {
        return jdbc.sql("""
                        select * from (
                            select 'PAYMENT' as type, reference, reference as payment_reference, idempotency_key as client_reference,
                                   case when (amount * 100)::bigint % 100 = 95 then amount - 0.50 else amount end as amount,
                                   currency, settles_at as settled_at
                              from fake_psp_payments where final_status = 'SUCCEEDED' and not lost
                            union all
                            select 'REFUND', reference, payment_reference, idempotency_key, amount, currency, settles_at
                              from fake_psp_refunds where final_status = 'SUCCEEDED'
                            union all
                            select 'CHARGEBACK', 'cb_' || substr(reference, 5), reference, idempotency_key, amount, currency,
                                   settles_at + make_interval(secs => :cbSeconds)
                              from fake_psp_payments
                             where final_status = 'SUCCEEDED' and not lost and (amount * 100)::bigint % 100 = 96
                        ) lines
                        where settled_at >= :from and settled_at < :to and settled_at <= :now
                        order by settled_at, type, reference""")
                .param("cbSeconds", chargebackAfter.toMillis() / 1000.0)
                .param("from", Timestamp.from(from))
                .param("to", Timestamp.from(to))
                .param("now", Timestamp.from(now))
                .query((rs, row) -> new PspSettlementLine(rs.getString("type"), rs.getString("reference"),
                        rs.getString("payment_reference"), rs.getString("client_reference"), rs.getBigDecimal("amount"),
                        rs.getString("currency").trim(), rs.getTimestamp("settled_at").toInstant()))
                .list();
    }

    private static FakePayment map(ResultSet rs, int row) throws SQLException {
        String status = rs.getString("final_status");
        return new FakePayment(rs.getString("reference"), rs.getString("client_reference"), rs.getBigDecimal("amount"),
                rs.getString("currency"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("settles_at").toInstant(), status == null ? null : PspStatus.valueOf(status),
                rs.getBoolean("lost"));
    }
}
