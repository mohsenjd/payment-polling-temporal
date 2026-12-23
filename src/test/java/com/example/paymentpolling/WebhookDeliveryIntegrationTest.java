package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.merchant.FakeMerchantController;
import com.example.paymentpolling.notification.WebhookDeliveryService;
import java.math.BigDecimal;
import java.time.Duration;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Merchants look up what happened to their webhooks and redeliver them; the fake merchant goes down on request. */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18089",
        "spring.temporal.test-server.enabled=true",
        "demo.notifications.retry-window=6s",
        "demo.notifications.max-interval=2s",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
        "demo.settlement.daily-run=false",
        "demo.webhook-deliveries.on-demand-sends-per-minute=1", // refills slower than the test runs, even on CI
        "demo.webhook-deliveries.on-demand-burst=6",
})
class WebhookDeliveryIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired FakeMerchantController merchant;
    @Autowired JdbcClient jdbc;
    @Autowired WebhookDeliveryService service;

    private TestRestTemplate deliv() {
        return TestMerchants.as(http, "m_deliv");
    }

    private TestRestTemplate other() {
        return TestMerchants.as(http, "m_deliv_other");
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
    void failedAttemptsAreVisibleAndARedeliveryResolvesTheDeadLetter() {
        merchant.outage(true);
        UUID a = pay(deliv(), "31.00");
        UUID b = pay(deliv(), "32.00");
        UUID dlA = awaitDeadLetter(a);
        UUID dlB = awaitDeadLetter(b);

        // Every automatic attempt, newest first, with Temporal's attempt number and what the endpoint said.
        List<Map<String, Object>> attempts = (List<Map<String, Object>>) deliv()
                .getForObject("/api/webhook/deliveries?paymentId=" + b, Map.class).get("deliveries");
        assertThat(attempts).hasSizeGreaterThanOrEqualTo(2).allSatisfy(d -> assertThat(d)
                .containsEntry("eventId", b + ":SUCCEEDED").containsEntry("eventType", "payment.succeeded")
                .containsEntry("trigger", "AUTOMATIC").containsEntry("delivered", false)
                .containsEntry("httpStatus", 503).containsEntry("error", "Your endpoint answered 503")
                .containsEntry("url", "http://localhost:18089/fake-merchant/webhook"));
        assertThat(attempts).extracting(d -> (Integer) d.get("attempt")).isSortedAccordingTo((x, y) -> y - x).contains(1);
        assertThat((List<?>) deliv().getForObject("/api/webhook/deliveries?failed=true&type=payment.succeeded", Map.class)
                .get("deliveries")).hasSizeGreaterThanOrEqualTo(attempts.size() * 2);
        assertThat((List<?>) deliv().getForObject("/api/webhook/deliveries?failed=false", Map.class).get("deliveries")).isEmpty();

        // Redelivering while the endpoint is still down: recorded, not delivered, the dead letter stays open.
        Map<String, Object> down = deliv().postForObject("/api/webhook/deliveries/" + b + ":SUCCEEDED/redeliver", null, Map.class);
        assertThat(down).containsEntry("delivered", false).containsEntry("status", 503).containsEntry("deadLetterResolved", null);
        assertThat(status(dlB)).isEqualTo("OPEN");

        // Back up. Ops replay A: recorded as a REPLAY.
        merchant.outage(false);
        assertThat(ops().postForEntity("/api/admin/dead-letters/" + dlA + "/replay", null, String.class).getStatusCode().is2xxSuccessful()).isTrue();
        await().atMost(Duration.ofSeconds(30)).until(() -> "REPLAYED".equals(status(dlA)));
        assertThat(events(deliv(), a + ":SUCCEEDED")).last().satisfies(d -> assertThat(d)
                .containsEntry("trigger", "REPLAY").containsEntry("delivered", true).containsEntry("httpStatus", 200));

        // The merchant redelivers B itself: delivered, and its dead letter is resolved so ops don't replay it again.
        Map<String, Object> up = deliv().postForObject("/api/webhook/deliveries/" + b + ":SUCCEEDED/redeliver", null, Map.class);
        assertThat(up).containsEntry("delivered", true).containsEntry("status", 200)
                .containsEntry("deadLetterResolved", dlB.toString());
        assertThat(status(dlB)).isEqualTo("RESOLVED");
        assertThat(merchant.list()).anyMatch(e -> (b + ":SUCCEEDED").equals(e.eventId()));
        List<Map<String, Object>> history = events(deliv(), b + ":SUCCEEDED");
        assertThat(history.get(0)).containsEntry("trigger", "AUTOMATIC"); // oldest first
        assertThat(history).last().satisfies(d -> assertThat(d).containsEntry("trigger", "REDELIVERY").containsEntry("delivered", true));

        // In the merchant's audit trail.
        List<Map<String, Object>> audit = (List<Map<String, Object>>) deliv()
                .getForObject("/api/audit?action=WEBHOOK_REDELIVERED", Map.class).get("items");
        assertThat(audit).hasSize(2).extracting(e -> String.valueOf(((Map<String, Object>) e.get("details")).get("delivered")))
                .containsExactly("true", "false");
    }

    @Test
    @SuppressWarnings("unchecked")
    void pagedPerMerchantLimitedAndCleanedUp() {
        for (int i = 0; i < 3; i++) {
            assertThat(other().postForObject("/api/webhook/test", null, Map.class)).containsEntry("delivered", true);
        }
        Map<String, Object> first = other().getForObject("/api/webhook/deliveries?type=webhook.test&limit=2", Map.class);
        List<Map<String, Object>> page1 = (List<Map<String, Object>>) first.get("deliveries");
        assertThat(page1).hasSize(2).allSatisfy(d -> assertThat(d).containsEntry("trigger", "TEST").containsEntry("attempt", null));
        Map<String, Object> second = other().getForObject("/api/webhook/deliveries?type=webhook.test&limit=2&before=" + first.get("next"), Map.class);
        assertThat((List<?>) second.get("deliveries")).hasSize(1);
        assertThat(second.get("next")).isNull();
        assertThat(other().getForEntity("/api/webhook/deliveries?limit=0", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // Test events aren't redelivered; another merchant's events don't exist for you.
        String testEvent = (String) page1.get(0).get("eventId");
        assertThat(other().postForEntity("/api/webhook/deliveries/" + testEvent + "/redeliver", null, String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(deliv().getForEntity("/api/webhook/deliveries/" + testEvent, String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(deliv().postForEntity("/api/webhook/deliveries/" + testEvent + "/redeliver", null, String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // Test webhooks and redeliveries share a small budget (6 here: 3 tests above + 3 redeliveries), then 429.
        UUID p = pay(other(), "33.00");
        await().atMost(Duration.ofSeconds(30)).until(() -> merchant.list().stream().anyMatch(e -> (p + ":SUCCEEDED").equals(e.eventId())));
        String url = "/api/webhook/deliveries/" + p + ":SUCCEEDED/redeliver";
        for (int i = 0; i < 3; i++) {
            assertThat(other().postForObject(url, null, Map.class)).containsEntry("delivered", true);
        }
        ResponseEntity<String> limited = other().postForEntity(url, null, String.class);
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Integer.parseInt(limited.getHeaders().getFirst("Retry-After"))).isBetween(1, 60);
        assertThat(other().postForEntity("/api/webhook/test", null, String.class).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // Ops see the same log for any merchant; merchants can't use the ops view.
        assertThat((List<?>) ops().getForObject("/api/admin/webhook-deliveries/m_deliv_other?type=webhook.test", Map.class)
                .get("deliveries")).hasSize(3);
        assertThat(ops().getForEntity("/api/admin/webhook-deliveries/m_deliv_other/" + testEvent, List.class).getBody()).hasSize(1);
        assertThat(other().getForEntity("/api/admin/webhook-deliveries/m_deliv_other", String.class).getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(http.getForEntity("/api/webhook/deliveries", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(ops().getForEntity("/api/webhook/deliveries", String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // Older than the retention: not shown, and deleted by the cleanup.
        jdbc.sql("""
                insert into webhook_deliveries (merchant_id, event_id, event_type, url, trigger, delivered, duration_ms, attempted_at)
                values ('m_deliv_other', 'old-event', 'webhook.test', 'http://x', 'TEST', true, 1, now() - interval '40 days')""").update();
        assertThat(other().getForEntity("/api/webhook/deliveries/old-event", String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        service.cleanUp();
        assertThat(jdbc.sql("select count(*) from webhook_deliveries where event_id = 'old-event'").query(Integer.class).single()).isZero();
        assertThat((List<?>) other().getForObject("/api/webhook/deliveries?type=webhook.test", Map.class).get("deliveries")).hasSize(3);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> events(TestRestTemplate as, String eventId) {
        return as.getForObject("/api/webhook/deliveries/" + eventId, List.class);
    }

    private UUID awaitDeadLetter(UUID payment) {
        return await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.sql("""
                        select id from dead_letters where payment_id = ? and channel = 'MERCHANT_WEBHOOK' and status = 'OPEN'""")
                .param(payment).query(UUID.class).optional().orElse(null), id -> id != null);
    }

    private String status(UUID deadLetter) {
        return jdbc.sql("select status from dead_letters where id = ?").param(deadLetter).query(String.class).single();
    }

    @SuppressWarnings("unchecked")
    private UUID pay(TestRestTemplate as, String amount) {
        var res = as.postForEntity("/api/payments", Map.of("amount", new BigDecimal(amount), "currency", "EUR",
                "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
