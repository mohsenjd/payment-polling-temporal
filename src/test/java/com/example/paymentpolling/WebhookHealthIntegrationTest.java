package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.example.paymentpolling.merchant.FakeMerchantController;
import com.example.paymentpolling.notification.DeliveryErrors;
import com.example.paymentpolling.notification.EmailSender;
import com.example.paymentpolling.notification.WebhookHealthService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * A merchant endpoint that keeps failing is warned twice, then paused: automatic webhooks are held, not retried
 * into dead letters. A successful test webhook resumes it, and the held ones are then sent. The checks run on a
 * clock the test moves ({@link WebhookHealthService#check(Instant)}), not the schedule.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18091",
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
        "demo.settlement.daily-run=false",
        "demo.webhook-deliveries.on-demand-sends-per-minute=600",
        "demo.webhook-deliveries.on-demand-burst=50",
        "demo.webhook-health.min-failures=2",
        "demo.webhook-health.check-interval=1h", // the test runs the checks itself
})
class WebhookHealthIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired FakeMerchantController merchant;
    @Autowired WebhookHealthService health;
    @Autowired JdbcClient jdbc;
    @MockitoSpyBean EmailSender email;

    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_health");
    }

    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }

    @AfterEach
    void endpointBackUp() {
        merchant.outage(false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void warnedTwicePausedHeldThenResumedByATestAndCaughtUp() {
        assertThat(contact(shop(), "not an address").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(contact(shop(), "hooks@shop.test").getBody()).containsEntry("state", "HEALTHY")
                .containsEntry("contactEmail", "hooks@shop.test");

        // Down: two failed test webhooks make it FAILING, with the time it would be paused.
        merchant.outage(true);
        for (int i = 0; i < 2; i++) {
            assertThat(shop().postForObject("/api/webhook/test", null, Map.class)).containsEntry("delivered", false);
        }
        Map<String, Object> failing = shop().getForObject("/api/webhook/health", Map.class);
        assertThat(failing).containsEntry("state", "FAILING").containsEntry("failedAttempts", 2)
                .containsEntry("lastError", "Your endpoint answered 503");
        Instant since = Instant.parse((String) failing.get("failingSince"));
        assertThat(Instant.parse((String) failing.get("pausesAt"))).isEqualTo(since.plus(Duration.ofHours(72)));
        assertThat((Map<String, Object>) shop().getForObject("/api/webhook", Map.class).get("health")).containsEntry("state", "FAILING");

        // Too early: nothing. After 1 h: the first warning, once. After 24 h: the second.
        health.check(since.plus(Duration.ofMinutes(30)));
        verify(email, never()).send(eq("hooks@shop.test"), anyString(), anyString());
        health.check(since.plus(Duration.ofHours(2)));
        health.check(since.plus(Duration.ofHours(3)));
        verify(email, times(1)).send(eq("hooks@shop.test"), eq("Webhooks to your endpoint are failing"),
                contains("we will pause webhooks to it on"));
        health.check(since.plus(Duration.ofHours(25)));
        verify(email, times(1)).send(eq("hooks@shop.test"), eq("Webhooks to your endpoint are still failing"), anyString());

        // After 72 h: paused, and told so.
        health.check(since.plus(Duration.ofHours(73)));
        verify(email).send(eq("hooks@shop.test"), eq("We paused webhooks to your endpoint"), contains("POST /api/webhook/test"));
        assertThat(shop().getForObject("/api/webhook/health", Map.class)).containsEntry("state", "PAUSED").containsEntry("pausesAt", null);

        // A payment while paused: its webhook is held, not sent, retried or dead-lettered.
        UUID p = pay("34.00");
        String event = p + ":SUCCEEDED";
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.sql("select count(*) from webhook_deliveries where event_id = ?")
                .param(event).query(Integer.class).single() > 0);
        assertThat(events(event)).singleElement().satisfies(d -> assertThat(d).containsEntry("trigger", "AUTOMATIC")
                .containsEntry("held", true).containsEntry("delivered", false).containsEntry("error", DeliveryErrors.HELD));
        assertThat(shop().getForObject("/api/webhook/health", Map.class)).containsEntry("heldWebhooks", 1);
        assertThat(jdbc.sql("select count(*) from dead_letters where payment_id = ?").param(p).query(Integer.class).single()).isZero();
        assertThat(merchant.list()).noneMatch(e -> event.equals(e.eventId()));

        // Fixed: a test webhook gets through and resumes it. The held webhook goes out at the next check.
        merchant.outage(false);
        assertThat(shop().postForObject("/api/webhook/test", null, Map.class)).containsEntry("delivered", true);
        assertThat(shop().getForObject("/api/webhook/health", Map.class)).containsEntry("state", "HEALTHY").containsEntry("heldWebhooks", 1);
        health.check(Instant.now());
        assertThat(merchant.list()).anyMatch(e -> event.equals(e.eventId()));
        assertThat(events(event)).last().satisfies(d -> assertThat(d).containsEntry("trigger", "CATCH_UP")
                .containsEntry("delivered", true).containsEntry("held", false));
        assertThat(shop().getForObject("/api/webhook/health", Map.class)).containsEntry("heldWebhooks", 0);
        health.check(Instant.now()); // sent once
        assertThat(events(event).stream().filter(d -> "CATCH_UP".equals(d.get("trigger")))).hasSize(1);

        // In the merchant's own trail: paused and resumed by the app ("system").
        List<Map<String, Object>> audit = (List<Map<String, Object>>) shop().getForObject("/api/audit?limit=100", Map.class).get("items");
        assertThat(audit).filteredOn(e -> e.get("action").toString().startsWith("WEBHOOK_ENDPOINT"))
                .extracting(e -> e.get("action") + " by " + e.get("actor"))
                .containsExactly("WEBHOOK_ENDPOINT_RESUMED by system", "WEBHOOK_ENDPOINT_PAUSED by system");
    }

    @Test
    void opsPauseAndResume_anewUrlResumesToo() {
        TestRestTemplate other = TestMerchants.as(http, "m_health_other");
        assertThat(ops().postForEntity("/api/admin/webhook-health/m_health_other/pause", Map.of("note", "merchant asked"), Map.class)
                .getBody()).containsEntry("state", "PAUSED");
        assertThat(ops().postForEntity("/api/admin/webhook-health/m_health_other/pause", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(ops().postForEntity("/api/admin/webhook-health/m_nobody/pause", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ops().getForObject("/api/admin/webhook-health?state=PAUSED", List.class).toString()).contains("m_health_other");
        assertThat(ops().getForEntity("/api/admin/webhook-health?state=SAD", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(other.getForEntity("/api/admin/webhook-health", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(ops().getForEntity("/api/webhook/health", String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(ops().postForEntity("/api/admin/webhook-health/m_health_other/resume", null, Map.class).getBody())
                .containsEntry("state", "HEALTHY");
        assertThat(ops().postForEntity("/api/admin/webhook-health/m_health_other/resume", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        // Paused again, then the merchant moves to a new URL: a new endpoint, so the pause ends.
        ops().postForEntity("/api/admin/webhook-health/m_health_other/pause", null, Map.class);
        other.exchange("/api/webhook", HttpMethod.PUT, new HttpEntity<>(Map.of("url", "https://203.0.113.10/hooks")), Map.class);
        assertThat(other.getForObject("/api/webhook/health", Map.class)).containsEntry("state", "HEALTHY");
    }

    private ResponseEntity<Map> contact(TestRestTemplate as, String address) {
        return as.exchange("/api/webhook/contact", HttpMethod.PUT, new HttpEntity<>(Map.of("email", address)), Map.class);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> events(String eventId) {
        return shop().getForObject("/api/webhook/deliveries/" + eventId, List.class);
    }

    @SuppressWarnings("unchecked")
    private UUID pay(String amount) {
        var res = shop().postForEntity("/api/payments", Map.of("amount", new BigDecimal(amount), "currency", "EUR",
                "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
