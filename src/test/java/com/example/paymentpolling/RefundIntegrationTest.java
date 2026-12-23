package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.merchant.FakeMerchantController;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.psp.PspClient;
import com.example.paymentpolling.refund.RefundRepository;
import com.example.paymentpolling.refund.RefundStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;

/** Refunds over real HTTP: API → refund workflow → fake provider → Postgres → customer email + merchant webhook. */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18084",
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.psp.fake-refund-settle-min=0s",
        "demo.psp.fake-refund-settle-max=0s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
})
class RefundIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired PaymentRepository payments;
    @Autowired RefundRepository refunds;
    @Autowired FakeMerchantController merchant;
    @Autowired PspClient psp;

    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_ref");
    }

    @Test
    void fullRefundSettlesAndNotifiesCustomerAndMerchant() {
        UUID payment = paid("25.00");

        var res = refund(payment, Map.of("reason", "returned item"));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(res.getBody()).containsEntry("status", "PENDING").containsEntry("requestedBy", "merchant m_ref");
        assertThat(new BigDecimal(res.getBody().get("amount").toString())).isEqualByComparingTo("25.00"); // no amount: all of it
        UUID refund = UUID.fromString((String) res.getBody().get("id"));

        awaitRefund(refund, RefundStatus.SUCCEEDED);
        assertThat(refunds.findById(refund).orElseThrow().getPspReference()).startsWith("re_");
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(merchant.list())
                .filteredOn(e -> (refund + ":SUCCEEDED").equals(e.eventId()))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.type()).isEqualTo("refund.succeeded");
                    assertThat(e.refundId()).isEqualTo(refund);
                    assertThat(e.paymentId()).isEqualTo(payment);
                }));

        Map<?, ?> summary = shop().getForObject("/api/payments/" + payment + "/refunds", Map.class);
        assertThat(money(summary.get("refunded"))).isEqualByComparingTo("25.00");
        assertThat(money(summary.get("refundable"))).isEqualByComparingTo("0");
        assertThat((List<?>) summary.get("items")).hasSize(1);
        assertThat(shop().getForObject("/api/payments/" + payment + "/refunds/" + refund, Map.class))
                .containsEntry("status", "SUCCEEDED").containsEntry("reason", "returned item");
        // The payment itself stays SUCCEEDED: it was paid. Nothing is left to refund.
        assertThat(payments.findById(payment).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(refund(payment, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void partialRefundsNeverAddUpToMoreThanWasPaid() {
        UUID payment = paid("30.00");
        assertThat(refund(payment, Map.of("amount", 10)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(refund(payment, Map.of("amount", new BigDecimal("12.50"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        var tooMuch = refund(payment, Map.of("amount", new BigDecimal("7.51")));
        assertThat(tooMuch.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat((String) tooMuch.getBody().get("detail")).startsWith("At most 7.50 EUR can still be refunded");

        assertThat(refund(payment, Map.of("amount", new BigDecimal("7.50"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
                money(shop().getForObject("/api/payments/" + payment + "/refunds", Map.class).get("refunded"))).isEqualByComparingTo("30.00"));
    }

    @Test
    void concurrentRefundsCantOverRefund() throws Exception {
        UUID payment = paid("25.00");

        // 8 refunds of 5.00 at once against 25.00: the payment row is locked while each checks what's left.
        var pool = Executors.newFixedThreadPool(8);
        var calls = new ArrayList<Callable<HttpStatus>>();
        for (int i = 0; i < 8; i++) {
            calls.add(() -> HttpStatus.valueOf(refund(payment, Map.of("amount", 5)).getStatusCode().value()));
        }
        var results = new ArrayList<HttpStatus>();
        for (var f : pool.invokeAll(calls)) {
            results.add(f.get());
        }
        pool.shutdown();

        assertThat(results).filteredOn(s -> s == HttpStatus.CREATED).hasSize(5);
        assertThat(results).filteredOn(s -> s == HttpStatus.CONFLICT).hasSize(3); // nothing left
        assertThat(refunds.findByPaymentIdOrderByCreatedAt(payment)).hasSize(5);
    }

    @Test
    void idempotencyKeyMakesARetrySafe() {
        UUID payment = paid("20.00");
        var first = refundWithKey(payment, Map.of("amount", 5), "refund-attempt-1");
        var retry = refundWithKey(payment, Map.of("amount", new BigDecimal("5.00")), "refund-attempt-1");

        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(retry.getBody().get("id")).isEqualTo(first.getBody().get("id"));
        assertThat(refunds.findByPaymentIdOrderByCreatedAt(payment)).hasSize(1);

        assertThat(refundWithKey(payment, Map.of("amount", 6), "refund-attempt-1").getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void failedRefundFreesItsAmountAgain() {
        UUID payment = paid("20.00");
        var res = refund(payment, Map.of("amount", new BigDecimal("5.13"))); // the fake provider fails refunds ending in .13
        UUID refund = UUID.fromString((String) res.getBody().get("id"));

        awaitRefund(refund, RefundStatus.FAILED);
        assertThat(refunds.findById(refund).orElseThrow().getFailureReason()).isEqualTo("refund_declined");
        awaitMerchantEvent(refund + ":FAILED");
        // No money moved, so the whole amount can still be refunded.
        assertThat(money(shop().getForObject("/api/payments/" + payment + "/refunds", Map.class).get("refundable")))
                .isEqualByComparingTo("20.00");
    }

    @Test
    void onlySucceededPaymentsAndValidAmountsAreRefundable() {
        UUID declined = create("10.13");
        awaitStatus(declined, PaymentStatus.FAILED);
        var notPaid = refund(declined, Map.of());
        assertThat(notPaid.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(notPaid.getBody().get("detail")).isEqualTo("Only a succeeded payment can be refunded; this one is FAILED");

        UUID payment = paid("20.00");
        assertThat(errors(refund(payment, Map.of("amount", 0)))).containsEntry("amount", "must be greater than 0");
        assertThat(errors(refund(payment, Map.of("amount", new BigDecimal("1.234")))))
                .containsEntry("amount", "must have at most 2 decimal places in EUR");
        assertThat(refunds.findByPaymentIdOrderByCreatedAt(payment)).isEmpty();
    }

    @Test
    void merchantsRefundOnlyTheirOwnAndSupportMayRefundAny() {
        UUID payment = paid("20.00");
        String path = "/api/payments/" + payment + "/refunds";

        assertThat(TestMerchants.as(http, "m_other").postForEntity(path, Map.of(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(TestMerchants.as(http, "m_other").getForEntity(path, String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(http.postForEntity(path, Map.of(), String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.withBasicAuth("prometheus", "metrics-change-me").postForEntity(path, Map.of(), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        var bySupport = http.withBasicAuth("ops", "ops-change-me").postForEntity(path, Map.of("amount", 3), Map.class);
        assertThat(bySupport.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(bySupport.getBody().get("requestedBy")).isEqualTo("ops user ops");
    }

    /** The provider enforces the limit too: a refund the app wrongly let through would still be refused there. */
    @Test
    void providerRefusesToRefundMoreThanWasPaid() {
        String ref = psp.createPayment(UUID.randomUUID(), new BigDecimal("10.00"), "EUR"); // settles instantly here
        assertThat(psp.createRefund(ref, UUID.randomUUID(), new BigDecimal("6.00"), "EUR").amount()).isEqualByComparingTo("6.00");
        UUID retried = UUID.randomUUID();
        var once = psp.createRefund(ref, retried, new BigDecimal("4.00"), "EUR");
        assertThat(psp.createRefund(ref, retried, new BigDecimal("4.00"), "EUR").reference()).isEqualTo(once.reference()); // idempotent

        var refused = org.assertj.core.api.Assertions.catchThrowableOfType(HttpClientErrorException.class,
                () -> psp.createRefund(ref, UUID.randomUUID(), new BigDecimal("0.01"), "EUR"));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(refused.getResponseBodyAsString()).isEqualTo("amount_exceeds_refundable");
    }

    // ---------------------------------------------------------------- helpers

    private ResponseEntity<Map> refund(UUID payment, Map<String, ?> body) {
        return shop().postForEntity("/api/payments/" + payment + "/refunds", body, Map.class);
    }

    private ResponseEntity<Map> refundWithKey(UUID payment, Map<String, ?> body, String key) {
        var headers = new HttpHeaders();
        headers.set("Idempotency-Key", key);
        return shop().postForEntity("/api/payments/" + payment + "/refunds", new HttpEntity<>(new HashMap<>(body), headers), Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> errors(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        return (Map<String, String>) res.getBody().get("errors");
    }

    private UUID paid(String amount) {
        UUID id = create(amount);
        awaitStatus(id, PaymentStatus.SUCCEEDED);
        return id;
    }

    private UUID create(String amount) {
        var res = shop().postForEntity("/api/payments", Map.of("amount", new BigDecimal(amount), "currency", "EUR",
                "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) res.getBody().get("id"));
    }

    private void awaitStatus(UUID id, PaymentStatus expected) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(expected));
    }

    private void awaitRefund(UUID id, RefundStatus expected) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(refunds.findById(id).orElseThrow().getStatus()).isEqualTo(expected));
    }

    private void awaitMerchantEvent(String eventId) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(merchant.list()).extracting(MerchantNotification::eventId).contains(eventId));
    }

    private static BigDecimal money(Object o) {
        return new BigDecimal(o.toString());
    }
}
