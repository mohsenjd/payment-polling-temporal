package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.example.paymentpolling.notification.EmailSender;
import com.example.paymentpolling.watchdog.WatchdogService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;

/**
 * The dead man's switch: Alertmanager's Watchdog heartbeat arms it; when heartbeats stop for longer than
 * {@code silent-after}, on-call is emailed once, and once more when they are back. Checks run on a clock the test moves.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.temporal.test-server.enabled=true",
        "demo.settlement.daily-run=false",
        "demo.watchdog.check-interval=4m", // the test runs the checks itself (must stay below silent-after, 5m)
})
class WatchdogIntegrationTest {

    private static final String ONCALL = "oncall@payments.example.test";

    @Autowired TestRestTemplate http;
    @Autowired WatchdogService watchdog;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean EmailSender email;

    /** What Alertmanager's webhook receiver posts (trimmed to what the app reads). */
    private static Map<String, Object> notification(String alertname, String status) {
        return Map.of("version", "4", "status", status, "receiver", "heartbeat",
                "alerts", List.of(Map.of("status", status, "labels", Map.of("alertname", alertname))));
    }

    @Test
    void silenceIsReportedOnceAndRecoveryOnce() {
        // Not armed yet (no Alertmanager has ever sent a heartbeat): a long silence means nothing.
        watchdog.check(Instant.now().plus(Duration.ofHours(2)));
        verify(email, never()).send(anyString(), anyString(), anyString());

        // Only the monitoring account (or ops) may send heartbeats, and only a firing Watchdog alert counts.
        assertThat(http.postForEntity("/api/watchdog/heartbeat", notification("Watchdog", "firing"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(TestMerchants.as(http, "m_other").postForEntity("/api/watchdog/heartbeat", notification("Watchdog", "firing"),
                String.class).getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
        TestRestTemplate alertmanager = http.withBasicAuth("prometheus", "metrics-change-me");
        assertThat(alertmanager.postForEntity("/api/watchdog/heartbeat", notification("PaymentAppDown", "firing"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(alertmanager.postForEntity("/api/watchdog/heartbeat", notification("Watchdog", "firing"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        Instant beat = watchdog.state().lastHeartbeatAt();
        assertThat(watchdog.state().armedAt()).isNotNull();

        // Within silent-after (5m): quiet. Beyond it: one email, however many checks follow.
        watchdog.check(beat.plus(Duration.ofMinutes(4)));
        verify(email, never()).send(anyString(), anyString(), anyString());
        watchdog.check(beat.plus(Duration.ofMinutes(6)));
        watchdog.check(beat.plus(Duration.ofMinutes(7)));
        verify(email, times(1)).send(eq(ONCALL), startsWith("[WATCHDOG] Alerts are not getting through"), anyString());
        assertThat(watchdog.state().silenceNotifiedAt()).isNotNull();

        // The heartbeat is back: one recovery email, and the switch is ready for the next silence.
        clearInvocations(email);
        watchdog.heartbeat(beat.plus(Duration.ofMinutes(8)));
        watchdog.check(beat.plus(Duration.ofMinutes(8)));
        watchdog.check(beat.plus(Duration.ofMinutes(9)));
        verify(email, times(1)).send(anyString(), anyString(), anyString());
        verify(email).send(eq(ONCALL), eq("[WATCHDOG] Alerts get through again"), anyString());
        assertThat(watchdog.state().silenceNotifiedAt()).isNull();
    }
}
