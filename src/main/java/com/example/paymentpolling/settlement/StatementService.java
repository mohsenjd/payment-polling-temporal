package com.example.paymentpolling.settlement;

import com.example.paymentpolling.config.SettlementProperties;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Merchants' daily statements. Only for a day reconciled in full (run after the day ended), so a statement never
 * changes once a merchant has it, except if ops re-run the day after a correction from the provider.
 */
@Service
public class StatementService {

    private final JdbcClient jdbc;
    private final SettlementStore store;
    private final SettlementProperties settings;
    private final Clock clock;

    public StatementService(JdbcClient jdbc, SettlementStore store, SettlementProperties settings) {
        this.jdbc = jdbc;
        this.store = store;
        this.settings = settings;
        this.clock = Clock.systemUTC();
    }

    /** 409 with Retry-After: the day isn't reconciled in full yet. */
    public static class NotReadyException extends ResponseStatusException {
        private final long retryAfterSeconds;

        NotReadyException(String detail, long retryAfterSeconds) {
            super(HttpStatus.CONFLICT, detail);
            this.retryAfterSeconds = retryAfterSeconds;
        }

        @Override
        public HttpHeaders getHeaders() {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
            return headers;
        }
    }

    public boolean merchantExists(String merchantId) {
        return jdbc.sql("select count(*) from merchants where id = ?").param(merchantId).query(Long.class).single() > 0;
    }

    public Statement statement(String merchantId, LocalDate date) {
        Instant now = clock.instant();
        Instant dayEnds = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        if (now.isBefore(dayEnds)) {
            throw new NotReadyException("The statement for " + date + " is ready once the day has ended (UTC) and been "
                    + "reconciled against the provider's settlement report, usually within " + fmt(settings.sweepInterval())
                    + " after midnight UTC", Duration.between(now, dayEnds).plus(settings.sweepInterval()).toSeconds());
        }
        Instant reconciledAt = store.reconciledAt(date).orElseThrow(() -> new NotReadyException("The statement for "
                + date + " isn't ready yet: the day hasn't been reconciled against the provider's settlement report. "
                + "That is retried every " + fmt(settings.sweepInterval()) + ".", settings.sweepInterval().toSeconds()));
        List<Statement.Item> items = items(merchantId, date);
        return new Statement(merchantId, date, reconciledAt, totals(items), items);
    }

    /** The day's lines that moved this merchant's money: its payments and their chargebacks, and its refunds. */
    private List<Statement.Item> items(String merchantId, LocalDate date) {
        return jdbc.sql("""
                        select l.type, l.settled_at, l.reference, l.amount, l.currency,
                               coalesce(p.id, r.payment_id) as payment_id, r.id as refund_id,
                               coalesce(p.idempotency_key, rp.idempotency_key) as idempotency_key
                          from settlement_lines l
                          left join payments p on l.type in ('PAYMENT', 'CHARGEBACK') and p.id = (case
                                when l.client_reference ~ '^[0-9a-fA-F-]{36}$' then l.client_reference::uuid end)
                          left join refunds r on l.type = 'REFUND' and r.id = (case
                                when l.client_reference ~ '^[0-9a-fA-F-]{36}$' then l.client_reference::uuid end)
                          left join payments rp on rp.id = r.payment_id
                         where l.settlement_date = ? and coalesce(p.merchant_id, r.merchant_id) = ?
                         order by l.settled_at, l.type, l.reference""")
                .params(date, merchantId)
                .query((rs, row) -> new Statement.Item(rs.getString("type"), rs.getTimestamp("settled_at").toInstant(),
                        rs.getString("reference"), rs.getObject("payment_id", UUID.class), rs.getObject("refund_id", UUID.class),
                        rs.getString("idempotency_key"), rs.getBigDecimal("amount"), rs.getString("currency").trim()))
                .list();
    }

    private static List<Statement.Total> totals(List<Statement.Item> items) {
        Map<String, BigDecimal[]> sums = new TreeMap<>(); // currency -> payments, refunds, chargebacks
        Map<String, int[]> counts = new TreeMap<>();
        for (Statement.Item i : items) {
            int k = switch (i.type()) {
                case "PAYMENT" -> 0;
                case "REFUND" -> 1;
                default -> 2;
            };
            BigDecimal zero = BigDecimal.ZERO.setScale(2);
            sums.computeIfAbsent(i.currency(), c -> new BigDecimal[] {zero, zero, zero})[k] =
                    sums.get(i.currency())[k].add(i.amount());
            counts.computeIfAbsent(i.currency(), c -> new int[3])[k]++;
        }
        return sums.entrySet().stream().map(e -> {
            BigDecimal[] s = e.getValue();
            int[] n = counts.get(e.getKey());
            return new Statement.Total(e.getKey(), n[0], s[0], n[1], s[1], n[2], s[2], s[0].subtract(s[1]).subtract(s[2]));
        }).toList();
    }

    private static String fmt(Duration d) {
        return d.toString().substring(2).toLowerCase();
    }
}
