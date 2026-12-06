package com.example.paymentpolling;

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
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;

/**
 * Merchant endpoint down → webhook retries until the (short) retry window ends → dead letter →
 * merchant back → replay through the admin API → delivered exactly once. Then checks the metrics endpoint.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureObservability(tracing = false) // Spring Boot disables metrics export in tests unless asked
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
                .findByPaymentIdAndChannelAndStatus(paymentId, NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN)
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

        // closed dead letters can't be replayed or resolved again
        assertThat(ops().postForEntity("/api/admin/dead-letters/" + dl.getId() + "/resolve", Map.of("note", "x"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void openDeadLetterCanBeResolvedByHand() {
        merchant.outage(true);
        UUID paymentId = create();
        DeadLetter dl = await().atMost(Duration.ofSeconds(60)).until(() -> deadLetters
                .findByPaymentIdAndChannelAndStatus(paymentId, NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN)
                .orElse(null), java.util.Objects::nonNull);
        merchant.outage(false);

        var res = ops().postForEntity("/api/admin/dead-letters/" + dl.getId() + "/resolve",
                Map.of("note", "merchant confirmed via support ticket"), Map.class);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        var row = deadLetters.findById(dl.getId()).orElseThrow();
        assertThat(row.getStatus()).isEqualTo(DeadLetterStatus.RESOLVED);
        assertThat(row.getResolutionNote()).isEqualTo("merchant confirmed via support ticket");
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
                    .contains("temporal_");                           // Temporal SDK metrics
        });
    }

    private UUID create() {
        var res = shop().postForEntity("/api/payments", Map.of("merchantId", "m_dl", "amount", new BigDecimal("30.00"),
                "currency", "EUR", "customerEmail", "buyer@example.com"), Map.class);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
