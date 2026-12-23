package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.chargeback.ChargebackStore;
import com.example.paymentpolling.deadletter.DeadLetter;
import com.example.paymentpolling.deadletter.DeadLetterRepository;
import com.example.paymentpolling.deadletter.DeadLetterStatus;
import com.example.paymentpolling.merchant.FakeMerchantController;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A chargeback found on the settlement report, all the way to the merchant over real HTTP: webhook and email, the
 * payment shows it, refunds are refused, the merchant's audit trail has it, and a re-run sends nothing twice.
 * {@code .96} is charged back as soon as it settles here.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18086",
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.psp.fake-chargeback-after=0s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
        "demo.notifications.retry-window=8s",
        "demo.notifications.max-interval=2s",
        "demo.settlement.daily-run=false",
})
class ChargebackIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired PaymentRepository payments;
    @Autowired ChargebackStore chargebacks;
    @Autowired DeadLetterRepository deadLetters;
    @Autowired FakeMerchantController merchant;
    @Autowired JdbcClient jdbc;

    private final LocalDate today = LocalDate.now(ZoneOffset.UTC);

    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_charge");
    }

    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aChargebackReachesTheMerchantOnceAndBlocksRefunds() {
        UUID payment = succeeded("40.96");
        // Before the report: refundable as usual.
        assertThat(((Map<String, Object>) shop().getForObject("/api/payments/" + payment + "/refunds", Map.class)).get("refundable"))
                .isEqualTo(40.96);

        runDay();
        var cb = chargebacks.forPayment(payment).orElseThrow();
        assertThat(cb.reference()).isEqualTo("cb_" + payments.findById(payment).orElseThrow().getPspReference().substring(4));
        await().atMost(Duration.ofSeconds(30)).until(() -> chargebacks.find(cb.id()).orElseThrow().notifiedAt() != null);

        MerchantNotification event = merchant.list().stream().filter(e -> (cb.id() + ":CHARGED_BACK").equals(e.eventId()))
                .findFirst().orElseThrow();
        assertThat(event.type()).isEqualTo("payment.charged_back");
        assertThat(event.status()).isEqualTo("CHARGED_BACK");
        assertThat(event.paymentId()).isEqualTo(payment);
        assertThat(event.chargebackId()).isEqualTo(cb.id());
        assertThat(event.refundId()).isNull();
        assertThat(event.amount()).isEqualByComparingTo("40.96");
        assertThat(event.merchantId()).isEqualTo("m_charge");

        // The payment shows it (one and a list), still SUCCEEDED: it was paid, then reversed.
        Map<String, Object> view = shop().getForObject("/api/payments/" + payment, Map.class);
        assertThat(view).containsEntry("status", "SUCCEEDED");
        assertThat((Map<String, Object>) view.get("chargeback")).containsEntry("reference", cb.reference())
                .containsEntry("amount", 40.96).containsEntry("currency", "EUR").containsEntry("id", cb.id().toString());
        List<Map<String, Object>> items = (List<Map<String, Object>>) shop().getForObject("/api/payments?limit=10", Map.class).get("items");
        assertThat(items).filteredOn(i -> payment.toString().equals(i.get("id"))).singleElement()
                .satisfies(i -> assertThat(i.get("chargeback")).isNotNull());

        // No refund on top of the chargeback: the customer would be paid twice.
        var refused = shop().postForEntity("/api/payments/" + payment + "/refunds", Map.of("amount", new BigDecimal("1.00")), Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refused.getBody().toString()).contains("charged back");
        assertThat(((Map<String, Object>) shop().getForObject("/api/payments/" + payment + "/refunds", Map.class)).get("refundable"))
                .isEqualTo(0.0);
        assertThat(http.withBasicAuth("ops", "ops-change-me").postForEntity("/api/payments/" + payment + "/refunds",
                Map.of(), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // support can't either

        // In the merchant's own audit trail, by the provider, with amount and currency only.
        List<Map<String, Object>> audit = (List<Map<String, Object>>) shop()
                .getForObject("/api/audit?action=CHARGEBACK_RECEIVED&paymentId=" + payment, Map.class).get("items");
        assertThat(audit).singleElement().satisfies(e -> {
            assertThat(e).containsEntry("actorType", "PROVIDER").containsEntry("actor", "provider");
            assertThat((Map<String, Object>) e.get("details")).isEqualTo(Map.of("amount", "40.96", "currency", "EUR"));
        });

        // A re-run finds it again, and records and sends nothing new.
        runDay();
        assertThat(jdbc.sql("select count(*) from chargebacks where payment_id = ?").param(payment).query(Long.class).single())
                .isEqualTo(1);
        assertThat(jdbc.sql("select count(*) from audit_events where action = 'CHARGEBACK_RECEIVED' and payment_id = ?")
                .param(payment).query(Long.class).single()).isEqualTo(1);
        assertThat(chargebacks.toNotify(10)).isEmpty();
    }

    @Test
    void aWebhookThatGivesUpIsDeadLetteredWithItsChargebackAndReplayed() {
        UUID payment = succeeded("50.96");
        merchant.outage(true);
        try {
            runDay();
            UUID cb = chargebacks.forPayment(payment).orElseThrow().id();
            DeadLetter dl = await().atMost(Duration.ofSeconds(60)).until(
                    () -> deadLetters.findByChargebackIdAndChannelAndStatus(cb, com.example.paymentpolling.deadletter
                            .NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN).orElse(null), d -> d != null);
            assertThat(dl.getPaymentId()).isEqualTo(payment);
            assertThat(dl.getRefundId()).isNull();
            await().atMost(Duration.ofSeconds(30)).until(() -> chargebacks.find(cb).orElseThrow().notifiedAt() != null);

            merchant.outage(false);
            assertThat(ops().postForEntity("/api/admin/dead-letters/" + dl.getId() + "/replay", null, Void.class)
                    .getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            await().atMost(Duration.ofSeconds(30)).until(() -> deadLetters.findById(dl.getId()).orElseThrow().getStatus()
                    == DeadLetterStatus.REPLAYED);
            assertThat(merchant.list()).filteredOn(e -> (cb + ":CHARGED_BACK").equals(e.eventId())).singleElement()
                    .satisfies(e -> assertThat(e.type()).isEqualTo("payment.charged_back"));
        } finally {
            merchant.outage(false);
        }
    }

    /** Starts today's run and waits for it to complete. */
    private void runDay() {
        Instant before = Instant.now();
        assertThat(ops().postForEntity("/api/admin/settlements/" + today + "/run", null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).until(() ->
                jdbc.sql("select status, completed_at from settlement_runs where settlement_date = ?").param(today)
                        .query((rs, row) -> rs.getString("status").equals("COMPLETED")
                                && !rs.getTimestamp("completed_at").toInstant().isBefore(before)).optional().orElse(false));
    }

    @SuppressWarnings("unchecked")
    private UUID succeeded(String amount) {
        var res = shop().postForEntity("/api/payments", Map.of("amount", new BigDecimal(amount), "currency", "EUR",
                "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) res.getBody().get("id"));
        await().atMost(Duration.ofSeconds(30)).until(() -> payments.findById(id).orElseThrow().getStatus() == PaymentStatus.SUCCEEDED);
        return id;
    }
}
