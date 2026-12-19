package com.example.paymentpolling.notification;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** How each merchant's webhook endpoint is doing (see V17), and its held webhooks. */
@Repository
public class WebhookHealthStore {

    public record Health(String merchantId, Instant failingSince, int failures, Instant lastFailureAt, String lastError,
                         Instant lastSuccessAt, int warningsSent, Instant pausedAt, String pausedBy) {

        public static Health none(String merchantId) {
            return new Health(merchantId, null, 0, null, null, null, 0, null, null);
        }

        public boolean paused() {
            return pausedAt != null;
        }
    }

    /** A held webhook not yet delivered: the latest held attempt at the event. */
    public record Held(String eventId, java.util.UUID paymentId, java.util.UUID refundId, java.util.UUID chargebackId,
                       Instant heldAt) {
    }

    private final JdbcClient jdbc;

    public WebhookHealthStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Health> find(String merchantId) {
        return jdbc.sql("select * from webhook_endpoint_health where merchant_id = ?").param(merchantId)
                .query(WebhookHealthStore::map).optional();
    }

    public boolean paused(String merchantId) {
        return jdbc.sql("select paused_at is not null from webhook_endpoint_health where merchant_id = ?")
                .param(merchantId).query(Boolean.class).optional().orElse(false);
    }

    /**
     * The endpoint accepted a webhook: healthy again, warnings start over. Leaves a pause to {@link #resume}.
     * @return whether the endpoint is paused
     */
    public boolean succeeded(String merchantId) {
        return jdbc.sql("""
                        insert into webhook_endpoint_health (merchant_id, last_success_at) values (?, now())
                        on conflict (merchant_id) do update set failing_since = null, failures = 0, warnings_sent = 0,
                            last_error = null, last_success_at = now(), updated_at = now()
                        returning paused_at is not null""")
                .param(merchantId).query(Boolean.class).single();
    }

    public void failed(String merchantId, String error) {
        jdbc.sql("""
                        insert into webhook_endpoint_health (merchant_id, failing_since, failures, last_failure_at, last_error)
                        values (?, now(), 1, now(), ?)
                        on conflict (merchant_id) do update set
                            failing_since = coalesce(webhook_endpoint_health.failing_since, now()),
                            failures = webhook_endpoint_health.failures + 1,
                            last_failure_at = now(), last_error = excluded.last_error, updated_at = now()""")
                .params(merchantId, truncate(error, 500)).update();
    }

    /**
     * The merchant's row if it is failing and not paused, locked until the caller's transaction ends; empty if not,
     * or if another instance is checking it right now (so a warning is never sent twice).
     */
    public Optional<Health> lockFailing(String merchantId) {
        return jdbc.sql("""
                        select * from webhook_endpoint_health where merchant_id = ? and failing_since is not null
                           and paused_at is null for update skip locked""")
                .param(merchantId).query(WebhookHealthStore::map).optional();
    }

    /** The merchant's row, locked until the caller's transaction ends (created if missing). */
    public Health lock(String merchantId) {
        jdbc.sql("insert into webhook_endpoint_health (merchant_id) values (?) on conflict do nothing").param(merchantId).update();
        return jdbc.sql("select * from webhook_endpoint_health where merchant_id = ? for update").param(merchantId)
                .query(WebhookHealthStore::map).single();
    }

    public void setWarningsSent(String merchantId, int n) {
        jdbc.sql("update webhook_endpoint_health set warnings_sent = ?, updated_at = now() where merchant_id = ?")
                .params(n, merchantId).update();
    }

    public void pause(String merchantId, String by) {
        jdbc.sql("update webhook_endpoint_health set paused_at = now(), paused_by = ?, updated_at = now() where merchant_id = ?")
                .params(by, merchantId).update();
    }

    /** Not paused, and healthy until it fails again. */
    public void resume(String merchantId) {
        jdbc.sql("""
                        update webhook_endpoint_health set paused_at = null, paused_by = null, failing_since = null,
                            failures = 0, warnings_sent = 0, updated_at = now() where merchant_id = ?""")
                .param(merchantId).update();
    }

    /** Failing or paused endpoints, paused first, then the longest failing. {@code state}: FAILING, PAUSED or null (both). */
    public List<Health> troubled(String state, int limit) {
        String where = switch (state == null ? "" : state) {
            case "PAUSED" -> "paused_at is not null";
            case "FAILING" -> "paused_at is null and failing_since is not null";
            default -> "paused_at is not null or failing_since is not null";
        };
        return jdbc.sql("select * from webhook_endpoint_health where " + where
                        + " order by paused_at nulls last, failing_since limit ?")
                .param(limit).query(WebhookHealthStore::map).list();
    }

    public int countPaused() {
        return jdbc.sql("select count(*) from webhook_endpoint_health where paused_at is not null").query(Integer.class).single();
    }

    public int countFailing() {
        return jdbc.sql("select count(*) from webhook_endpoint_health where failing_since is not null and paused_at is null")
                .query(Integer.class).single();
    }

    public String contactEmail(String merchantId) {
        return jdbc.sql("select webhook_contact_email from merchants where id = ?").param(merchantId)
                .query((rs, row) -> rs.getString(1)).optional().orElse(null);
    }

    public void setContactEmail(String merchantId, String email) {
        jdbc.sql("update merchants set webhook_contact_email = ? where id = ?").params(email, merchantId).update();
    }

    /** Merchants with held webhooks not yet delivered, attempted since {@code since}. */
    public List<String> merchantsWithHeld(Instant since) {
        return jdbc.sql("""
                        select distinct d.merchant_id from webhook_deliveries d
                         where d.held and d.attempted_at >= ?
                           and not exists (select 1 from webhook_deliveries x where x.merchant_id = d.merchant_id
                                              and x.event_id = d.event_id and (x.delivered or x.error = ?))""")
                .params(Timestamp.from(since), DeliveryErrors.SUPERSEDED).query(String.class).list();
    }

    /** The merchant's held webhooks not yet delivered, oldest first: the order they would have been sent in. */
    public List<Held> held(String merchantId, Instant since, int limit) {
        return jdbc.sql("""
                        select event_id, payment_id, refund_id, chargeback_id, min(attempted_at) as held_at
                          from webhook_deliveries d
                         where d.merchant_id = ? and d.held and d.attempted_at >= ?
                           and not exists (select 1 from webhook_deliveries x where x.merchant_id = d.merchant_id
                                              and x.event_id = d.event_id and (x.delivered or x.error = ?))
                         group by event_id, payment_id, refund_id, chargeback_id
                         order by held_at limit ?""")
                .params(merchantId, Timestamp.from(since), DeliveryErrors.SUPERSEDED, limit)
                .query((rs, row) -> new Held(rs.getString("event_id"), rs.getObject("payment_id", java.util.UUID.class),
                        rs.getObject("refund_id", java.util.UUID.class), rs.getObject("chargeback_id", java.util.UUID.class),
                        rs.getTimestamp("held_at").toInstant()))
                .list();
    }

    public int countHeld(String merchantId, Instant since) {
        return jdbc.sql("""
                        select count(distinct event_id) from webhook_deliveries d
                         where d.merchant_id = ? and d.held and d.attempted_at >= ?
                           and not exists (select 1 from webhook_deliveries x where x.merchant_id = d.merchant_id
                                              and x.event_id = d.event_id and (x.delivered or x.error = ?))""")
                .params(merchantId, Timestamp.from(since), DeliveryErrors.SUPERSEDED).query(Integer.class).single();
    }

    private static Health map(ResultSet rs, int row) throws SQLException {
        return new Health(rs.getString("merchant_id"), instant(rs, "failing_since"), rs.getInt("failures"),
                instant(rs, "last_failure_at"), rs.getString("last_error"), instant(rs, "last_success_at"),
                rs.getInt("warnings_sent"), instant(rs, "paused_at"), rs.getString("paused_by"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
