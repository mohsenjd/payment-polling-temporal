package com.example.paymentpolling.watchdog;

import com.example.paymentpolling.config.WatchdogProperties;
import com.example.paymentpolling.notification.EmailSender;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The dead man's switch for alerting. Prometheus fires {@code Watchdog} all the time and Alertmanager sends it here
 * every minute, so a heartbeat proves the whole path works: rules evaluated, alert routed, notification delivered.
 * When the heartbeats stop, nothing else in that path can say so, so the app emails on-call itself, directly over
 * SMTP, once; and again when they are back.
 *
 * <p>It only watches once armed by a first heartbeat, so an app without Alertmanager (tests, a laptop) stays quiet.
 * It doesn't cover the app being down at the same time; production should also send the heartbeat to an outside
 * dead man's switch (README, "Routing alerts").
 */
@Service
public class WatchdogService {

    private static final Logger log = LoggerFactory.getLogger(WatchdogService.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final EmailSender email;
    private final WatchdogProperties props;

    public WatchdogService(JdbcClient jdbc, TransactionTemplate tx, EmailSender email, WatchdogProperties props,
                           MeterRegistry registry) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.email = email;
        this.props = props;
        Gauge.builder("watchdog.heartbeat.age", this, w -> w.state().ageSeconds(Instant.now()))
                .description("Seconds since Alertmanager's last Watchdog heartbeat (NaN before the first)")
                .baseUnit("seconds").register(registry);
    }

    public record State(Instant armedAt, Instant lastHeartbeatAt, Instant silenceNotifiedAt) {
        double ageSeconds(Instant now) {
            return lastHeartbeatAt == null ? Double.NaN : Duration.between(lastHeartbeatAt, now).toMillis() / 1000.0;
        }
    }

    public State state() {
        return jdbc.sql("select armed_at, last_heartbeat_at, silence_notified_at from watchdog where id = 1")
                .query((rs, n) -> new State(instant(rs.getTimestamp(1)), instant(rs.getTimestamp(2)), instant(rs.getTimestamp(3))))
                .single();
    }

    /** Alertmanager delivered the Watchdog alert: the path works. A recovery email follows at the next check. */
    public void heartbeat(Instant now) {
        jdbc.sql("""
                        update watchdog set last_heartbeat_at = greatest(coalesce(last_heartbeat_at, :now), :now),
                               armed_at = coalesce(armed_at, :now), updated_at = now()
                         where id = 1""")
                .param("now", Timestamp.from(now)).update();
    }

    @Scheduled(initialDelayString = "${demo.watchdog.check-interval}", fixedDelayString = "${demo.watchdog.check-interval}")
    public void check() {
        try {
            check(Instant.now());
        } catch (RuntimeException e) {
            // e.g. SMTP down: nothing was recorded, so the next check tries again.
            log.warn("Watchdog check failed: {}", e.toString());
        }
    }

    /** Locks the row (one instance at a time), so each email goes out once; it fails with the email, and is retried. */
    public void check(Instant now) {
        tx.executeWithoutResult(s -> {
            State st = jdbc.sql("select armed_at, last_heartbeat_at, silence_notified_at from watchdog where id = 1 for update")
                    .query((rs, n) -> new State(instant(rs.getTimestamp(1)), instant(rs.getTimestamp(2)), instant(rs.getTimestamp(3))))
                    .single();
            if (st.armedAt() == null) {
                return; // never heard from Alertmanager: not set up here, nothing to miss
            }
            boolean silent = Duration.between(st.lastHeartbeatAt(), now).compareTo(props.silentAfter()) > 0;
            if (silent && st.silenceNotifiedAt() == null) {
                log.error("No Watchdog heartbeat from Alertmanager since {}: alerts are not reaching anyone",
                        TIME.format(st.lastHeartbeatAt()));
                email.send(props.email(), "[WATCHDOG] Alerts are not getting through: no heartbeat since "
                        + TIME.format(st.lastHeartbeatAt()), silentBody(st, now));
                jdbc.sql("update watchdog set silence_notified_at = :now, updated_at = now() where id = 1")
                        .param("now", Timestamp.from(now)).update();
            } else if (!silent && st.silenceNotifiedAt() != null) {
                log.info("Watchdog heartbeat is back (last {}): alerts get through again", TIME.format(st.lastHeartbeatAt()));
                email.send(props.email(), "[WATCHDOG] Alerts get through again",
                        "Alertmanager's Watchdog heartbeat is back (last one at " + TIME.format(st.lastHeartbeatAt()) + ").\n\n"
                                + "Alerts that fired while it was down were not delivered: check Prometheus's alerts page "
                                + "(http://localhost:9090/alerts) and the Payments dashboard for anything still firing.\n");
                jdbc.sql("update watchdog set silence_notified_at = null, updated_at = now() where id = 1").update();
            }
        });
    }

    private String silentBody(State st, Instant now) {
        return "The app has had no Watchdog heartbeat from Alertmanager since " + TIME.format(st.lastHeartbeatAt())
                + " (" + Math.round(Duration.between(st.lastHeartbeatAt(), now).toSeconds() / 60.0) + " min; expected every minute).\n\n"
                + "Prometheus or Alertmanager is down, or can't reach the app: any other alert that fires now reaches "
                + "nobody.\n\n"
                + "Check:\n"
                + "- Prometheus is up and evaluating rules: http://localhost:9090/alerts (Watchdog should be firing)\n"
                + "- Alertmanager is up and has the Watchdog alert: http://localhost:9093\n"
                + "- Alertmanager can reach the app: its log shows failed webhook notifications for receiver \"heartbeat\"\n\n"
                + "Until it is fixed, watch the Payments dashboard by hand. You will get one more email when the heartbeat "
                + "is back. Runbook: README, \"Watchdog\".\n";
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
