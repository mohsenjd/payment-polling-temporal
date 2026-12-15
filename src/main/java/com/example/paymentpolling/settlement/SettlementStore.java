package com.example.paymentpolling.settlement;

import com.example.paymentpolling.psp.PspSettlementLine;
import com.example.paymentpolling.workflow.SettlementResult;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** The settlement tables. Writes are upserts or guarded updates, so activity retries and re-runs are harmless. */
@Component
public class SettlementStore {

    private final JdbcClient jdbc;

    public SettlementStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- runs ----------

    public record Run(LocalDate date, UUID runId, String status, Instant startedAt, Instant completedAt, Integer lines,
                      Integer matched, Integer pending, Integer discrepancies) {
    }

    public void startRun(LocalDate date, UUID runId) {
        jdbc.sql("""
                        insert into settlement_runs (settlement_date, run_id, status, started_at)
                        values (:d, :run, 'RUNNING', now())
                        on conflict (settlement_date) do update
                           set run_id = :run, status = 'RUNNING', started_at = now(), completed_at = null
                         where settlement_runs.run_id <> :run""")
                .param("d", date).param("run", runId).update();
    }

    public void finishRun(LocalDate date, UUID runId, SettlementResult r) {
        jdbc.sql("""
                        update settlement_runs
                           set status = 'COMPLETED', completed_at = now(), lines = :lines, matched = :matched,
                               pending = :pending, discrepancies = :discrepancies
                         where settlement_date = :d and run_id = :run""")
                .param("lines", r.lines()).param("matched", r.matched()).param("pending", r.pending())
                .param("discrepancies", r.discrepancies()).param("d", date).param("run", runId).update();
    }

    public Optional<Run> run(LocalDate date) {
        return jdbc.sql("select * from settlement_runs where settlement_date = ?").param(date).query(SettlementStore::mapRun).optional();
    }

    public List<Run> recentRuns(int limit) {
        return jdbc.sql("select * from settlement_runs order by settlement_date desc limit ?").param(limit)
                .query(SettlementStore::mapRun).list();
    }

    /**
     * A run that started after the day ended and completed: the whole day's report was checked. A run of a day still
     * going (today, on request) checks the report so far, so it doesn't count.
     */
    private static final String RECONCILED = "status = 'COMPLETED' and started_at >= (settlement_date + 1)::timestamp at time zone 'UTC'";

    /** When the day was reconciled in full (its run's completion), if it was. */
    public Optional<java.time.Instant> reconciledAt(LocalDate date) {
        return jdbc.sql("select completed_at from settlement_runs where settlement_date = ? and " + RECONCILED)
                .param(date).query((rs, row) -> rs.getTimestamp("completed_at").toInstant()).optional();
    }

    public boolean reconciled(LocalDate date) {
        return jdbc.sql("select count(*) from settlement_runs where settlement_date = ? and " + RECONCILED)
                .param(date).query(Long.class).single() > 0;
    }

    /** The latest day reconciled in full, if any. */
    public Optional<LocalDate> latestReconciled() {
        return jdbc.sql("select max(settlement_date) from settlement_runs where " + RECONCILED)
                .query(LocalDate.class).optional();
    }

    private static Run mapRun(ResultSet rs, int row) throws SQLException {
        Timestamp done = rs.getTimestamp("completed_at");
        return new Run(rs.getObject("settlement_date", LocalDate.class), rs.getObject("run_id", UUID.class),
                rs.getString("status"), rs.getTimestamp("started_at").toInstant(), done == null ? null : done.toInstant(),
                (Integer) rs.getObject("lines"), (Integer) rs.getObject("matched"), (Integer) rs.getObject("pending"),
                (Integer) rs.getObject("discrepancies"));
    }

    // ---------- report lines ----------

    public void saveLines(LocalDate date, List<PspSettlementLine> lines) {
        for (PspSettlementLine l : lines) {
            jdbc.sql("""
                            insert into settlement_lines (type, reference, settlement_date, payment_reference, client_reference,
                                                          amount, currency, settled_at)
                            values (?, ?, ?, ?, ?, ?, ?, ?)
                            on conflict (type, reference) do update
                               set settlement_date = excluded.settlement_date, amount = excluded.amount,
                                   currency = excluded.currency, settled_at = excluded.settled_at""")
                    .params(l.type(), l.reference(), date, l.paymentReference(), l.clientReference(), l.amount(),
                            l.currency(), Timestamp.from(l.settledAt()))
                    .update();
        }
    }

    /** What moved on a day, per line type and currency: the day's totals. */
    public record Total(String type, String currency, int count, BigDecimal amount) {
    }

    public List<Total> totals(LocalDate date) {
        return jdbc.sql("""
                        select type, currency, count(*) as n, sum(amount) as total from settlement_lines
                         where settlement_date = ? group by type, currency order by type, currency""")
                .param(date)
                .query((rs, row) -> new Total(rs.getString("type"), rs.getString("currency").trim(), rs.getInt("n"),
                        rs.getBigDecimal("total")))
                .list();
    }

    // ---------- discrepancies ----------

    /**
     * Records a discrepancy found by {@code runId}, or marks an existing one as seen again (a cleared one reopens;
     * a resolved one stays resolved). @return true if no run had found it before
     */
    public boolean upsertDiscrepancy(LocalDate date, DiscrepancyKind kind, String reference, UUID paymentId, UUID refundId,
                                     String merchantId, String ours, String theirs, BigDecimal amount, String currency,
                                     UUID runId) {
        return jdbc.sql("""
                        insert into settlement_discrepancies (id, settlement_date, kind, reference, payment_id, refund_id,
                                    merchant_id, ours, theirs, amount, currency, status, found_at, last_seen_run)
                        values (:id, :d, :kind, :ref, :payment, :refund, :merchant, :ours, :theirs, :amount, :currency,
                                'OPEN', now(), :run)
                        on conflict (settlement_date, kind, reference) do update
                           set last_seen_run = excluded.last_seen_run, ours = excluded.ours, theirs = excluded.theirs,
                               status = case when settlement_discrepancies.status = 'CLEARED' then 'OPEN'
                                             else settlement_discrepancies.status end,
                               resolved_at = case when settlement_discrepancies.status = 'CLEARED' then null
                                                  else settlement_discrepancies.resolved_at end,
                               resolved_by = case when settlement_discrepancies.status = 'CLEARED' then null
                                                  else settlement_discrepancies.resolved_by end,
                               resolution_note = case when settlement_discrepancies.status = 'CLEARED' then null
                                                      else settlement_discrepancies.resolution_note end
                        returning (xmax = 0) as inserted""")
                .param("id", UUID.randomUUID()).param("d", date).param("kind", kind.name()).param("ref", reference)
                .param("payment", paymentId).param("refund", refundId).param("merchant", merchantId)
                .param("ours", ours).param("theirs", theirs).param("amount", amount).param("currency", currency)
                .param("run", runId)
                .query(Boolean.class).single();
    }

    /** Open discrepancies of the day that {@code runId} didn't find again: cleared. @return how many */
    public int clearNotSeen(LocalDate date, UUID runId) {
        return jdbc.sql("""
                        update settlement_discrepancies
                           set status = 'CLEARED', resolved_at = now(), resolved_by = 'settlement re-run',
                               resolution_note = 'No longer found when the day was reconciled again'
                         where settlement_date = ? and status = 'OPEN' and last_seen_run <> ?""")
                .params(date, runId).update();
    }

    public long countOpen() {
        return jdbc.sql("select count(*) from settlement_discrepancies where status = 'OPEN'").query(Long.class).single();
    }

    public record Counts(String kind, String status, int count) {
    }

    public List<Counts> counts(LocalDate date) {
        return jdbc.sql("select kind, status, count(*) as n from settlement_discrepancies where settlement_date = ? "
                        + "group by kind, status order by kind, status")
                .param(date).query((rs, row) -> new Counts(rs.getString("kind"), rs.getString("status"), rs.getInt("n"))).list();
    }

    public Optional<Discrepancy> discrepancy(UUID id) {
        return jdbc.sql("select * from settlement_discrepancies where id = ?").param(id).query(SettlementStore::mapDiscrepancy).optional();
    }

    /** Newest first; filters optional. */
    public List<Discrepancy> discrepancies(String status, LocalDate date, DiscrepancyKind kind, int limit) {
        var where = new ArrayList<String>();
        var params = new ArrayList<Object>();
        if (status != null) { where.add("status = ?"); params.add(status); }
        if (date != null) { where.add("settlement_date = ?"); params.add(date); }
        if (kind != null) { where.add("kind = ?"); params.add(kind.name()); }
        params.add(limit);
        return jdbc.sql("select * from settlement_discrepancies" + (where.isEmpty() ? "" : " where " + String.join(" and ", where))
                        + " order by settlement_date desc, found_at desc, id limit ?")
                .params(params).query(SettlementStore::mapDiscrepancy).list();
    }

    /** OPEN → RESOLVED. @return false if it wasn't open */
    public boolean resolve(UUID id, String by, String note) {
        return jdbc.sql("""
                        update settlement_discrepancies set status = 'RESOLVED', resolved_at = now(), resolved_by = ?,
                               resolution_note = ? where id = ? and status = 'OPEN'""")
                .params(by, note, id).update() == 1;
    }

    private static Discrepancy mapDiscrepancy(ResultSet rs, int row) throws SQLException {
        Timestamp resolved = rs.getTimestamp("resolved_at");
        String currency = rs.getString("currency");
        return new Discrepancy(rs.getObject("id", UUID.class), rs.getObject("settlement_date", LocalDate.class),
                DiscrepancyKind.valueOf(rs.getString("kind")), rs.getString("reference"),
                rs.getObject("payment_id", UUID.class), rs.getObject("refund_id", UUID.class), rs.getString("merchant_id"),
                rs.getString("ours"), rs.getString("theirs"), rs.getBigDecimal("amount"),
                currency == null ? null : currency.trim(), rs.getString("status"),
                rs.getTimestamp("found_at").toInstant(), resolved == null ? null : resolved.toInstant(),
                rs.getString("resolved_by"), rs.getString("resolution_note"));
    }
}
