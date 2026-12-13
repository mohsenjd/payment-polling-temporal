package com.example.paymentpolling.chargeback;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ChargebackStore {

    private static final String COLUMNS = """
            id, payment_id, merchant_id, psp_reference, amount, currency, charged_back_at, recorded_at,
            notify_started_at, notified_at""";

    private final JdbcClient jdbc;

    public ChargebackStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Records it once per provider reference. Returns it if this call recorded it, empty if it already was. */
    public Optional<Chargeback> record(UUID paymentId, String merchantId, String reference, BigDecimal amount,
                                       String currency, Instant chargedBackAt) {
        return jdbc.sql("""
                        insert into chargebacks (id, payment_id, merchant_id, psp_reference, amount, currency, charged_back_at)
                        values (?, ?, ?, ?, ?, ?, ?)
                        on conflict (psp_reference) do nothing
                        returning""" + " " + COLUMNS)
                .params(UUID.randomUUID(), paymentId, merchantId, reference, amount, currency, Timestamp.from(chargedBackAt))
                .query(ChargebackStore::map).optional();
    }

    public Optional<Chargeback> find(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from chargebacks where id = ?").param(id).query(ChargebackStore::map).optional();
    }

    /** The payment's chargeback (the latest, should a provider ever charge one back twice in part). */
    public Optional<Chargeback> forPayment(UUID paymentId) {
        return jdbc.sql("select " + COLUMNS + " from chargebacks where payment_id = ? order by charged_back_at desc, id limit 1")
                .param(paymentId).query(ChargebackStore::map).optional();
    }

    /** Same, for a page of payments in one query. */
    public Map<UUID, Chargeback> forPayments(Collection<UUID> paymentIds) {
        if (paymentIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("select " + COLUMNS + " from chargebacks where payment_id = any(?) order by charged_back_at")
                .param(paymentIds.toArray(UUID[]::new)).query(ChargebackStore::map).list().stream()
                .collect(Collectors.toMap(Chargeback::paymentId, Function.identity(), (older, newer) -> newer));
    }

    /** Recorded, but no notification workflow started yet (oldest first). */
    public List<Chargeback> toNotify(int limit) {
        return jdbc.sql("select " + COLUMNS + " from chargebacks where notify_started_at is null order by recorded_at limit ?")
                .param(limit).query(ChargebackStore::map).list();
    }

    public void notifyStarted(UUID id) {
        jdbc.sql("update chargebacks set notify_started_at = coalesce(notify_started_at, now()) where id = ?").param(id).update();
    }

    public void notified(UUID id) {
        jdbc.sql("update chargebacks set notified_at = coalesce(notified_at, now()), notify_started_at = coalesce(notify_started_at, now()) where id = ?")
                .param(id).update();
    }

    private static Chargeback map(ResultSet rs, int row) throws SQLException {
        return new Chargeback(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
                rs.getString("merchant_id"), rs.getString("psp_reference"), rs.getBigDecimal("amount"),
                rs.getString("currency").trim(), rs.getTimestamp("charged_back_at").toInstant(),
                rs.getTimestamp("recorded_at").toInstant(), instant(rs.getTimestamp("notify_started_at")),
                instant(rs.getTimestamp("notified_at")));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
