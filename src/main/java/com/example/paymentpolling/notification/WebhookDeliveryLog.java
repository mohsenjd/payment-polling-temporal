package com.example.paymentpolling.notification;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Every webhook delivery attempt (see V16). Written outside any transaction, so a rollback can't lose it. */
@Repository
public class WebhookDeliveryLog {

    /** What sent it. */
    public enum Trigger {
        /** The notification activity and its retries. */
        AUTOMATIC,
        /** An ops replay of a dead letter. */
        REPLAY,
        /** {@code POST /api/webhook/test}. */
        TEST,
        /** {@code POST /api/webhook/deliveries/{eventId}/redeliver}. */
        REDELIVERY,
        /** A webhook held while the endpoint was paused, sent after it was resumed. */
        CATCH_UP
    }

    public record Delivery(long id, String eventId, String eventType, UUID paymentId, UUID refundId, UUID chargebackId,
                           String url, Trigger trigger, Integer attempt, boolean delivered, Integer httpStatus,
                           String error, int durationMs, Instant attemptedAt, boolean held) {
    }

    /** Filters for {@link #list}; null means any. */
    public record Filter(String eventType, Boolean failed, UUID paymentId, Long before, Instant since, int limit) {
    }

    private final JdbcClient jdbc;

    public WebhookDeliveryLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String merchantId, String eventId, String eventType, UUID paymentId, UUID refundId,
                       UUID chargebackId, String url, Trigger trigger, Integer attempt, boolean delivered,
                       Integer httpStatus, String error, int durationMs) {
        record(merchantId, eventId, eventType, paymentId, refundId, chargebackId, url, trigger, attempt, delivered,
                httpStatus, error, durationMs, false);
    }

    /** @param held not sent: the endpoint was paused (see V17) */
    public void record(String merchantId, String eventId, String eventType, UUID paymentId, UUID refundId,
                       UUID chargebackId, String url, Trigger trigger, Integer attempt, boolean delivered,
                       Integer httpStatus, String error, int durationMs, boolean held) {
        jdbc.sql("""
                        insert into webhook_deliveries (merchant_id, event_id, event_type, payment_id, refund_id,
                            chargeback_id, url, trigger, attempt, delivered, http_status, error, duration_ms, held)
                        values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(merchantId, eventId, eventType, paymentId, refundId, chargebackId, truncate(url, 2048),
                        trigger.name(), attempt, delivered, httpStatus, truncate(error, 500), durationMs, held)
                .update();
    }

    /** The merchant's attempts, newest first, matching the filter. */
    public List<Delivery> list(String merchantId, Filter f) {
        var sql = new StringBuilder("select * from webhook_deliveries where merchant_id = ? and attempted_at >= ?");
        List<Object> params = new ArrayList<>(List.of(merchantId, java.sql.Timestamp.from(f.since())));
        if (f.eventType() != null) {
            sql.append(" and event_type = ?");
            params.add(f.eventType());
        }
        if (f.failed() != null) {
            sql.append(" and delivered = ?");
            params.add(!f.failed());
        }
        if (f.paymentId() != null) {
            sql.append(" and payment_id = ?");
            params.add(f.paymentId());
        }
        if (f.before() != null) {
            sql.append(" and id < ?");
            params.add(f.before());
        }
        sql.append(" order by id desc limit ?");
        params.add(f.limit());
        return jdbc.sql(sql.toString()).params(params).query(WebhookDeliveryLog::map).list();
    }

    /** All attempts at one event, oldest first. */
    public List<Delivery> forEvent(String merchantId, String eventId, Instant since) {
        return jdbc.sql("""
                        select * from webhook_deliveries where merchant_id = ? and event_id = ? and attempted_at >= ?
                         order by id""")
                .params(merchantId, eventId, java.sql.Timestamp.from(since))
                .query(WebhookDeliveryLog::map).list();
    }

    /** Deletes attempts older than {@code cutoff}, a batch at a time so no single statement holds locks for long. */
    public int deleteOlderThan(Instant cutoff) {
        int total = 0;
        int deleted;
        do {
            deleted = jdbc.sql("""
                            delete from webhook_deliveries where id in (
                                select id from webhook_deliveries where attempted_at < ? limit 5000)""")
                    .param(java.sql.Timestamp.from(cutoff)).update();
            total += deleted;
        } while (deleted == 5000);
        return total;
    }

    private static Delivery map(ResultSet rs, int row) throws SQLException {
        return new Delivery(rs.getLong("id"), rs.getString("event_id"), rs.getString("event_type"),
                rs.getObject("payment_id", UUID.class), rs.getObject("refund_id", UUID.class),
                rs.getObject("chargeback_id", UUID.class), rs.getString("url"), Trigger.valueOf(rs.getString("trigger")),
                (Integer) rs.getObject("attempt"), rs.getBoolean("delivered"), (Integer) rs.getObject("http_status"),
                rs.getString("error"), rs.getInt("duration_ms"), rs.getTimestamp("attempted_at").toInstant(),
                rs.getBoolean("held"));
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
