package com.example.paymentpolling;

import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.audit.AuditAction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.deadletter.DeadLetter;
import com.example.paymentpolling.deadletter.DeadLetterRepository;
import com.example.paymentpolling.deadletter.DeadLetterStatus;
import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.merchant.FakeMerchantController;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;

/**
 * Merchant endpoint down → webhook retries until the (short) retry window ends → dead letter →
 * merchant back → replay through the admin API → delivered exactly once. Then checks the metrics endpoint.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureMetrics // Spring Boot disables metrics export in tests unless asked
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18082",
        "spring.temporal.test-server.enabled=true",
        "demo.notifications.retry-window=10s",
        "demo.notifications.max-interval=2s",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.merchant.fake-failure-rate=0",
})
class DeadLetterAndMetricsIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired AuditTrail audit;

    /** The payment API as merchant m_dl (its API key). */
    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_dl");
    }

    /** The demo ops account from application.yml. */
    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }
    @Autowired PaymentRepository payments;
    @Autowired DeadLetterRepository deadLetters;
    @Autowired FakeMerchantController merchant;

    @Test
    void failedWebhookIsDeadLetteredThenReplayed() {
        merchant.outage(true);
        UUID paymentId = create();

        DeadLetter dl = await().atMost(Duration.ofSeconds(60)).until(() -> deadLetters
                .findByPaymentIdAndChannelAndRefundIdIsNullAndChargebackIdIsNullAndStatus(paymentId, NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN)
                .orElse(null), java.util.Objects::nonNull);
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(dl.getLastError()).contains("503");
        assertThat(merchant.list()).extracting(MerchantNotification::paymentId).doesNotContain(paymentId);

        var open = ops().getForEntity("/api/admin/dead-letters?status=OPEN", List.class);
        assertThat(open.getBody()).extracting(o -> ((Map<?, ?>) o).get("id")).contains(dl.getId().toString());

        merchant.outage(false);
        assertThat(ops().postForEntity("/api/admin/dead-letters/" + dl.getId() + "/replay", null, Void.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(deadLetters.findById(dl.getId()).orElseThrow().getStatus()).isEqualTo(DeadLetterStatus.REPLAYED));
        assertThat(merchant.list()).extracting(MerchantNotification::eventId).containsOnlyOnce(paymentId + ":SUCCEEDED");
        assertThat(audit.find(new AuditTrail.Query(null, paymentId, null, null, null, null), 10, null).items())
                .singleElement().satisfies(e -> {
                    assertThat(e.action()).isEqualTo(AuditAction.DEAD_LETTER_REPLAY_STARTED);
                    assertThat(e.subjectId()).isEqualTo(dl.getId().toString());
                    assertThat(e.details()).containsEntry("channel", "MERCHANT_WEBHOOK");
                });

        // closed dead letters can't be replayed or resolved again
        assertThat(ops().postForEntity("/api/admin/dead-letters/" + dl.getId() + "/resolve", Map.of("note", "x"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void refundWebhookThatGivesUpIsDeadLetteredWithItsRefundAndReplayedAsARefundEvent() {
        UUID paymentId = create();
        await().atMost(Duration.ofSeconds(30)).until(() ->
                merchant.list().stream().anyMatch(e -> e.eventId().equals(paymentId + ":SUCCEEDED")));

        merchant.outage(true);
        var res = shop().postForEntity("/api/payments/" + paymentId + "/refunds", Map.of("amount", 10), Map.class);
        UUID refundId = UUID.fromString((String) res.getBody().get("id"));

        DeadLetter dl = await().atMost(Duration.ofSeconds(60)).until(() -> deadLetters
                .findByRefundIdAndChannelAndStatus(refundId, NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN)
                .orElse(null), java.util.Objects::nonNull);
        assertThat(dl.getPaymentId()).isEqualTo(paymentId);
        // The payment's own webhook was delivered earlier: no dead letter for it.
        assertThat(deadLetters.findByPaymentIdAndChannelAndRefundIdIsNullAndChargebackIdIsNullAndStatus(paymentId, NotificationChannel.MERCHANT_WEBHOOK,
                DeadLetterStatus.OPEN)).isEmpty();

        merchant.outage(false);
        assertThat(ops().postForEntity("/api/admin/dead-letters/" + dl.getId() + "/replay", null, Void.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(merchant.list())
                .filteredOn(e -> (refundId + ":SUCCEEDED").equals(e.eventId()))
                .extracting(MerchantNotification::type).containsExactly("refund.succeeded"));
        await().atMost(Duration.ofSeconds(10)).until(() ->
                deadLetters.findById(dl.getId()).orElseThrow().getStatus() == DeadLetterStatus.REPLAYED);
    }

    @Test
    void openDeadLetterCanBeResolvedByHand() {
        merchant.outage(true);
        UUID paymentId = create();
        DeadLetter dl = await().atMost(Duration.ofSeconds(60)).until(() -> deadLetters
                .findByPaymentIdAndChannelAndRefundIdIsNullAndChargebackIdIsNullAndStatus(paymentId, NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN)
                .orElse(null), java.util.Objects::nonNull);
        merchant.outage(false);

        var res = ops().postForEntity("/api/admin/dead-letters/" + dl.getId() + "/resolve",
                Map.of("note", "merchant confirmed via support ticket"), Map.class);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        var row = deadLetters.findById(dl.getId()).orElseThrow();
        assertThat(row.getStatus()).isEqualTo(DeadLetterStatus.RESOLVED);
        assertThat(row.getResolutionNote()).isEqualTo("merchant confirmed via support ticket");
        assertThat(audit.find(new AuditTrail.Query(null, paymentId, null, AuditAction.DEAD_LETTER_RESOLVED, null, null), 10, null)
                .items()).singleElement().satisfies(e -> assertThat(e.details()).containsEntry("note", "merchant confirmed via support ticket"));
    }

    @Test
    void prometheusEndpointExposesBusinessTemporalAndHttpClientMetrics() {
        UUID id = create();
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            String body = http.withBasicAuth("prometheus", "metrics-change-me").getForObject("/actuator/prometheus", String.class);
            assertThat(body)
                    .contains("payments_accepted_total")
                    .contains("payments_finalized_total{application=\"payment-polling-temporal\",status=\"SUCCEEDED\"}")
                    .contains("payment_time_to_final_seconds_bucket")
                    .contains("payments_pending{")
                    .contains("payments_pending_oldest_age_seconds")
                    .contains("dead_letters_open{")
                    .contains("dead_letters_recorded_total")
                    .contains("notifications_attempts_total")
                    .contains("http_client_requests_seconds_count")   // provider + merchant calls
                    .containsPattern("http_client_requests_seconds_bucket\\{[^}]*uri=\"/fake-psp/payments[^\"]*\",le=\"5\\.0\"}") // histogram
                    .contains("temporal_");                           // Temporal SDK metrics
        });
    }

    /**
     * Every metric the Grafana dashboard queries must exist, or its panel silently shows "No data" after a rename.
     * Metric names are what's left of each PromQL expression once label matchers, ranges, grouping clauses and
     * function calls are removed.
     */
    @Test
    void grafanaDashboardOnlyQueriesMetricsTheAppExports() throws Exception {
        UUID id = create();
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED));

        var dashboard = new tools.jackson.databind.ObjectMapper()
                .readTree(java.nio.file.Path.of("ops/grafana/dashboards/payments.json").toFile());
        var queried = new java.util.TreeSet<String>();
        for (var panel : dashboard.get("panels")) {
            for (var target : panel.path("targets")) {
                queried.addAll(metricNames(target.get("expr").asText()));
            }
        }
        queried.remove("up"); // made by Prometheus for each scrape target, not exported by the app
        // Created on their first failure; the dashboard shows "No data" until then, which reads correctly as none.
        queried.removeAll(java.util.Set.of("temporal_activity_execution_failed_total", "temporal_workflow_task_execution_failed_total"));
        assertThat(queried).as("metric names parsed from the dashboard").hasSizeGreaterThan(15);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            String body = http.withBasicAuth("prometheus", "metrics-change-me").getForObject("/actuator/prometheus", String.class);
            var exported = body.lines().filter(l -> !l.startsWith("#") && !l.isBlank())
                    .map(l -> l.split("[{ ]", 2)[0]).collect(java.util.stream.Collectors.toSet());
            assertThat(exported).as("metrics the app exports").containsAll(queried);
        });
    }

    static java.util.Set<String> metricNames(String promql) {
        String s = promql.replaceAll("\\{[^}]*}", " ")                               // label matchers
                .replaceAll("\\[[^\\]]*]", " ")                                    // ranges, incl. [$__range]
                .replaceAll("\\b(by|without|on|ignoring)\\s*\\([^)]*\\)", " "); // grouping labels
        var names = new java.util.HashSet<String>();
        var m = java.util.regex.Pattern.compile("\\b[a-zA-Z_:][a-zA-Z0-9_:]*+(?!\\s*\\()").matcher(s); // not a function
        while (m.find()) {
            if (!java.util.Set.of("and", "or", "unless", "bool", "offset").contains(m.group())) {
                names.add(m.group());
            }
        }
        return names;
    }

    private UUID create() {
        var res = shop().postForEntity("/api/payments", Map.of("merchantId", "m_dl", "amount", new BigDecimal("30.00"),
                "currency", "EUR", "customerEmail", "buyer@example.com"), Map.class);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
