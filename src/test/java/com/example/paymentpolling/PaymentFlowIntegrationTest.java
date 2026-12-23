package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.merchant.FakeMerchantController;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.notification.WebhookSecrets;
import com.example.paymentpolling.notification.WebhookSignature;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import java.math.BigDecimal;
import java.time.Duration;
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

/**
 * Whole flow over real HTTP: API → workflow → fake provider → Postgres → customer email + merchant webhook.
 * Postgres runs in Testcontainers; Temporal is the SDK's in-memory test server.
 * The fake provider settles instantly and never errors, so outcomes are deterministic.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18080",
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
})
class PaymentFlowIntegrationTest {

    @Autowired TestRestTemplate http;

    /** The payment API as merchant m_it (its API key). */
    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_it");
    }
    @Autowired PaymentRepository payments;
    @Autowired FakeMerchantController merchant;
    @Autowired WebhookSecrets secrets;
    @Autowired tools.jackson.databind.ObjectMapper json;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient jdbc;

    @Test
    void succeededPaymentIsStoredAndMerchantNotified() {
        UUID id = create("25.00");

        awaitStatus(id, PaymentStatus.SUCCEEDED);
        var row = payments.findById(id).orElseThrow();
        assertThat(row.getPspReference()).startsWith("psp_");
        assertThat(row.getFinalizedAt()).isNotNull();
        assertThat(row.getFinalizedBy()).isEqualTo("payment-" + id); // the activity read its workflow ID from Temporal
        awaitMerchantEvent(id + ":SUCCEEDED");
    }

    @Test
    void progressIsQueriedWhileTrackingRunsAndNotOnceTheWorkflowHasCompleted() {
        UUID pending = create("10.99"); // never settles
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(view(pending).get("tracking")).isNotNull());

        UUID done = create("25.00");
        awaitStatus(done, PaymentStatus.SUCCEEDED);
        awaitMerchantEvent(done + ":SUCCEEDED");
        // Final and its workflow completed: answered from the database alone.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            Map<?, ?> body = view(done);
            assertThat(body.get("status")).isEqualTo("SUCCEEDED");
            assertThat(body.containsKey("tracking") ? body.get("tracking") : null).isNull();
        });
    }

    private Map<?, ?> view(UUID id) {
        return shop().getForObject("/api/payments/" + id, Map.class);
    }

    @Test
    void merchantAcceptsOnlyFreshCorrectlySignedWebhooks() throws Exception {
        String body = json.writeValueAsString(new MerchantNotification("sig-test-" + UUID.randomUUID() + ":SUCCEEDED",
                "payment.succeeded", UUID.randomUUID(), "m_northwind", new BigDecimal("1.00"), "EUR", "SUCCEEDED", null,
                java.time.Instant.now()));
        var now = java.time.Instant.now();

        // Signed while m_northwind is mid-rotation (both secrets): accepted.
        assertThat(postWebhook(body, WebhookSignature.sign(body, now, secrets.forMerchant("m_northwind"))))
                .isEqualTo(HttpStatus.OK);
        // The same webhook captured and replayed 10 minutes later: rejected.
        assertThat(postWebhook(body, WebhookSignature.sign(body, now.minusSeconds(600), secrets.forMerchant("m_northwind"))))
                .isEqualTo(HttpStatus.BAD_REQUEST);
        // Unsigned, or signed only with the retired secret: rejected.
        assertThat(postWebhook(body, null)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(postWebhook(body, WebhookSignature.sign(body, now, java.util.List.of("northwind-2026-06"))))
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(merchant.list()).extracting(MerchantNotification::eventId).doesNotHaveDuplicates();
    }

    private HttpStatus postWebhook(String body, String signature) {
        var headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        if (signature != null) {
            headers.set(WebhookSignature.HEADER, signature);
        }
        return HttpStatus.valueOf(http.postForEntity("/fake-merchant/webhook",
                new org.springframework.http.HttpEntity<>(body, headers), String.class).getStatusCode().value());
    }

    @Test
    @SuppressWarnings("unchecked")
    void merchantListsItsOwnPaymentsNewestFirstPageByPage() {
        var lister = TestMerchants.as(http, "m_list");
        var created = new java.util.ArrayList<String>();
        for (String amount : java.util.List.of("25.00", "10.13", "25.00", "10.13", "25.00")) { // .13: declined
            var res = lister.postForEntity("/api/payments",
                    Map.of("amount", new BigDecimal(amount), "currency", "EUR", "customerEmail", "buyer@example.com"), Map.class);
            created.add((String) res.getBody().get("id"));
        }
        java.util.Collections.reverse(created); // newest first

        // Three pages of 2, 2 and 1, in order, nothing repeated or skipped; the last page has no cursor.
        var seen = new java.util.ArrayList<String>();
        String cursor = null;
        int pages = 0;
        do {
            Map<String, Object> page = lister.getForObject("/api/payments?limit=2" + (cursor == null ? "" : "&cursor=" + cursor), Map.class);
            var items = (java.util.List<Map<String, Object>>) page.get("items");
            items.forEach(i -> {
                seen.add((String) i.get("id"));
                assertThat(i.get("tracking")).isNull(); // no Temporal call per row
            });
            cursor = (String) page.get("nextCursor");
            pages++;
        } while (cursor != null);
        assertThat(seen).containsExactlyElementsOf(created);
        assertThat(pages).isEqualTo(3);

        // Filter by status, once the declined ones have settled.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
                (java.util.List<?>) lister.getForObject("/api/payments?status=FAILED", Map.class).get("items")).hasSize(2));

        // Another merchant doesn't see them; support (ops) does, but must say whose.
        var others = (java.util.List<Map<String, Object>>) shop().getForObject("/api/payments?limit=100", Map.class).get("items");
        assertThat(others).extracting(i -> i.get("id")).doesNotContainAnyElementsOf(created);
        var ops = http.withBasicAuth("ops", "ops-change-me");
        assertThat((java.util.List<?>) ops.getForObject("/api/payments?merchantId=m_list", Map.class).get("items")).hasSize(5);
        assertThat(ops.getForEntity("/api/payments", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // Bad input says what's wrong.
        assertThat(lister.getForEntity("/api/payments?merchantId=m_it", String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(lister.getForEntity("/api/payments?limit=0", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(lister.getForEntity("/api/payments?limit=101", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(lister.getForEntity("/api/payments?status=PAID", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(lister.getForEntity("/api/payments?cursor=garbage", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void merchantCancelsAPendingPayment() {
        UUID id = create("10.99"); // never settles on its own
        await().atMost(Duration.ofSeconds(30)).until(() -> payments.findById(id).orElseThrow().getPspReference() != null);

        // Another merchant can't, and can't tell the payment exists.
        assertThat(TestMerchants.as(http, "m_other").postForEntity("/api/payments/" + id + "/cancel", null, String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        var res = shop().postForEntity("/api/payments/" + id + "/cancel", null, Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(res.getBody().get("status")).isEqualTo("PENDING"); // the provider decides; GET shows the outcome

        awaitStatus(id, PaymentStatus.CANCELED);
        assertThat(payments.findById(id).orElseThrow().getFailureReason()).isEqualTo("Canceled at the request of merchant m_it");
        awaitMerchantEvent(id + ":CANCELED");
        assertThat(merchant.list()).filteredOn(e -> e.eventId().equals(id + ":CANCELED"))
                .extracting(MerchantNotification::type).containsOnly("payment.canceled");
        assertThat(jdbc.sql("select final_status from fake_psp_payments where client_reference = ?").param(id.toString())
                .query(String.class).single()).isEqualTo("CANCELED");

        // Final now: a second cancel is refused, with the status.
        var again = shop().postForEntity("/api/payments/" + id + "/cancel", null, Map.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody().get("status")).isEqualTo("CANCELED");
        @SuppressWarnings("unchecked")
        var canceled = (List<Map<String, Object>>) shop().getForObject("/api/payments?status=CANCELED&limit=100", Map.class).get("items");
        assertThat(canceled).extracting(i -> (Object) i.get("id")).contains(id.toString());
    }

    @Test
    void cancelingASettledPaymentIsRefused() {
        UUID id = create("25.00");
        awaitStatus(id, PaymentStatus.SUCCEEDED);

        var res = shop().postForEntity("/api/payments/" + id + "/cancel", null, Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(res.getBody().get("status")).isEqualTo("SUCCEEDED");
        assertThat(res.getBody().get("message")).isEqualTo("Payment is already final; it can no longer be canceled");
    }

    /** The provider side of a cancel that comes too late: it answers 409 with the status it settled at. */
    @Test
    void providerRefusesToCancelWhatItAlreadySettled(@Autowired com.example.paymentpolling.psp.PspClient psp) {
        String settled = psp.createPayment(UUID.randomUUID(), new BigDecimal("25.00"), "EUR"); // settles instantly here
        assertThat(psp.cancelPayment(settled).status()).isEqualTo(com.example.paymentpolling.psp.PspStatus.SUCCEEDED);

        String open = psp.createPayment(UUID.randomUUID(), new BigDecimal("25.99"), "EUR"); // never settles
        assertThat(psp.cancelPayment(open).status()).isEqualTo(com.example.paymentpolling.psp.PspStatus.CANCELED);
        assertThat(psp.cancelPayment(open).status()).isEqualTo(com.example.paymentpolling.psp.PspStatus.CANCELED); // idempotent
        assertThat(psp.getPayment(open).status()).isEqualTo(com.example.paymentpolling.psp.PspStatus.CANCELED);
    }

    @Test
    void declinedPaymentFails() {
        UUID id = create("10.13"); // fake provider always declines .13

        awaitStatus(id, PaymentStatus.FAILED);
        assertThat(payments.findById(id).orElseThrow().getFailureReason()).isEqualTo("insufficient_funds");
        awaitMerchantEvent(id + ":FAILED");
    }

    @Test
    void providerRejectionFailsWithoutReference() {
        UUID id = create("20000.00"); // over the fake provider's limit

        awaitStatus(id, PaymentStatus.FAILED);
        var row = payments.findById(id).orElseThrow();
        assertThat(row.getPspReference()).isNull();
        assertThat(row.getFailureReason()).isEqualTo("Rejected by provider: amount_too_large");
    }

    @Test
    void referenceTheProviderLosesExpiresEarlyInsteadOfPollingForMinutes() {
        UUID id = create("10.97"); // fake provider accepts it, then answers 404 for it

        // Polling timeout here is the default 3 minutes; the third "unknown" ends it within seconds.
        await().atMost(Duration.ofSeconds(30)).until(() -> payments.findById(id).orElseThrow().getStatus() == PaymentStatus.EXPIRED);
        var row = payments.findById(id).orElseThrow();
        assertThat(row.getFailureReason()).startsWith("Provider does not recognise reference " + row.getPspReference());
        awaitMerchantEvent(id + ":EXPIRED");
    }

    @Test
    void fakeProviderStoresPaymentsInPostgresAndCreatesAreIdempotent() {
        var headers = new org.springframework.http.HttpHeaders();
        headers.set("Idempotency-Key", "fake-psp-it-" + UUID.randomUUID());
        var body = Map.of("clientReference", UUID.randomUUID().toString(), "amount", new BigDecimal("12.00"), "currency", "EUR");
        var req = new org.springframework.http.HttpEntity<>(body, headers);

        var first = http.postForEntity("/fake-psp/payments", req, Map.class);
        var retry = http.postForEntity("/fake-psp/payments", req, Map.class);

        assertThat(retry.getBody().get("reference")).isEqualTo(first.getBody().get("reference"));
        assertThat(retry.getBody().get("status")).isEqualTo(first.getBody().get("status"));
        // In the database, not in memory: it is still known after an app restart.
        assertThat(jdbc.sql("select count(*) from fake_psp_payments where reference = ?")
                .param(first.getBody().get("reference")).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void checkNowOnPendingPaymentAsksWorkflowToPoll() {
        UUID id = create("10.99"); // fake provider never settles .99: stays PENDING

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(payments.findById(id).orElseThrow().getPspReference()).isNotNull());
        var res = shop().postForEntity("/api/payments/" + id + "/check-now", null, Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(res.getBody()).containsEntry("status", "PENDING");
    }

    @Test
    void checkNowOnFinalPaymentIsConflictNotServerError() {
        UUID id = create("25.00");
        awaitStatus(id, PaymentStatus.SUCCEEDED);
        awaitMerchantEvent(id + ":SUCCEEDED"); // workflow has completed

        var res = shop().postForEntity("/api/payments/" + id + "/check-now", null, Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(res.getBody()).containsEntry("status", "SUCCEEDED");
    }

    @Test
    void checkNowOnUnknownPaymentIsNotFound() {
        var res = shop().postForEntity("/api/payments/" + UUID.randomUUID() + "/check-now", null, String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void invalidRequestIsRejected() {
        var res = shop().postForEntity("/api/payments", Map.of("merchantId", "m", "amount", 0, "currency", "EURO",
                "customerEmail", "not-an-email"), String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void validationErrorsNameTheFieldAndReason() {
        var res = post(request("25.00", "EUR", "http://169.254.169.254/latest/meta-data/"));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errors(res)).containsEntry("merchantCallbackUrl", "must not point at a local, private or internal address");

        assertThat(errors(post(request("25.999", "EUR", null)))).containsEntry("amount", "must have at most 2 decimal places in EUR");
        assertThat(errors(post(request("100.50", "JPY", null)))).containsEntry("amount", "must be a whole number in JPY");
        assertThat(errors(post(request("10.00", "XYZ", null)))).containsEntry("currency", "must be an ISO 4217 currency code, e.g. EUR");
        assertThat(errors(post(request("10.00", "XAU", null)))).containsKey("currency");
        assertThat(errors(post(request("10.000", "KWD", null)))).containsKey("currency");
        assertThat(errors(post(request("123456789012345678.00", "EUR", null)))).containsEntry("amount", "is too large");
    }

    @Test
    void acceptsExactAmountsInEachCurrencyAndNormalisesCode() {
        assertThat(post(request("100", "JPY", null)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post(request("100.00", "JPY", null)).getStatusCode()).isEqualTo(HttpStatus.CREATED); // still a whole number
        var res = post(request("12.5", "eur", null));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(res.getBody()).containsEntry("currency", "EUR");
    }

    @Test
    void retryWithSameIdempotencyKeyReturnsSamePayment() {
        String key = UUID.randomUUID().toString();
        var first = postWithKey(request("25.00", "EUR", null), key);
        var retry = postWithKey(request("25", "eur", null), key); // same payment, written differently

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isNull();
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(retry.getBody().get("id")).isEqualTo(first.getBody().get("id"));
        assertThat(paymentsWithKey(key)).isEqualTo(1);
    }

    @Test
    void sameIdempotencyKeyForDifferentRequestIsRejected() {
        String key = UUID.randomUUID().toString();
        postWithKey(request("25.00", "EUR", null), key);

        var res = postWithKey(request("30.00", "EUR", null), key);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(paymentsWithKey(key)).isEqualTo(1);
    }

    @Test
    void idempotencyKeyIsScopedPerMerchant() {
        String key = UUID.randomUUID().toString();
        var a = postWithKey(request("25.00", "EUR", null), key);
        var other = request("25.00", "EUR", null);
        other.remove("merchantId"); // the merchant is whoever owns the API key
        var headers = new org.springframework.http.HttpHeaders();
        headers.set("Idempotency-Key", key);
        var b = TestMerchants.as(http, "m_other").postForEntity("/api/payments",
                new org.springframework.http.HttpEntity<>(other, headers), Map.class);

        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("id")).isNotEqualTo(a.getBody().get("id"));
    }

    @Test
    void concurrentRetriesWithSameKeyCreateOnePayment() throws Exception {
        String key = UUID.randomUUID().toString();
        var body = request("42.00", "EUR", null);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var start = new java.util.concurrent.CountDownLatch(1);
            var futures = java.util.stream.IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                start.await();
                return postWithKey(body, key);
            })).toList();
            start.countDown();
            var ids = new java.util.HashSet<Object>();
            for (var f : futures) {
                var res = f.get();
                assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
                ids.add(res.getBody().get("id"));
            }
            assertThat(ids).hasSize(1);
        }
        assertThat(paymentsWithKey(key)).isEqualTo(1);
    }

    @Test
    void malformedIdempotencyKeyIsRejected() {
        assertThat(errors(postWithKey(request("25.00", "EUR", null), "has spaces"))).containsKey("Idempotency-Key");
        assertThat(errors(postWithKey(request("25.00", "EUR", null), "x".repeat(256)))).containsKey("Idempotency-Key");
    }

    @Test
    void withoutIdempotencyKeyEveryRequestCreatesAPayment() {
        var a = post(request("25.00", "EUR", null));
        var b = post(request("25.00", "EUR", null));
        assertThat(b.getBody().get("id")).isNotEqualTo(a.getBody().get("id"));
    }

    @SuppressWarnings({"rawtypes"})
    private org.springframework.http.ResponseEntity<Map> postWithKey(Map<String, Object> body, String key) {
        var headers = new org.springframework.http.HttpHeaders();
        headers.set("Idempotency-Key", key);
        return shop().postForEntity("/api/payments", new org.springframework.http.HttpEntity<>(body, headers), Map.class);
    }

    private long paymentsWithKey(String key) {
        return payments.findAll().stream().filter(p -> key.equals(p.getIdempotencyKey())).count();
    }

    private Map<String, Object> request(String amount, String currency, String callbackUrl) {
        var body = new java.util.HashMap<String, Object>(Map.of("merchantId", "m_it", "amount", new BigDecimal(amount),
                "currency", currency, "customerEmail", "buyer@example.com"));
        if (callbackUrl != null) {
            body.put("merchantCallbackUrl", callbackUrl);
        }
        return body;
    }

    @SuppressWarnings({"rawtypes"})
    private org.springframework.http.ResponseEntity<Map> post(Map<String, Object> body) {
        return shop().postForEntity("/api/payments", body, Map.class);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Map<String, String> errors(org.springframework.http.ResponseEntity<Map> res) {
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        return (Map<String, String>) res.getBody().get("errors");
    }

    private UUID create(String amount) {
        var res = shop().postForEntity("/api/payments", Map.of(
                "merchantId", "m_it",
                "amount", new BigDecimal(amount),
                "currency", "EUR",
                "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) res.getBody().get("id"));
    }

    private void awaitStatus(UUID id, PaymentStatus expected) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(expected));
    }

    private void awaitMerchantEvent(String eventId) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(merchant.list()).extracting(MerchantNotification::eventId).contains(eventId));
    }
}
