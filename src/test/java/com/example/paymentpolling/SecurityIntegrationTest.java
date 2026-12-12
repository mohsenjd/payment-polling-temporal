package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Who may call what: the ops surface needs the right account; the merchant API and probes stay open. */
@Import(TestcontainersConfiguration.class)
@AutoConfigureObservability(tracing = false) // so /actuator/prometheus exists in a test
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.rate-limit.merchants.m_rl.requests-per-second=1", // same settings as MerchantKeysIntegrationTest:
        "demo.rate-limit.merchants.m_rl.burst=3",               // both share one app
        "demo.auth-failure-limit.trusted-proxies=127.0.0.1,::1", // tests pose as clients via X-Forwarded-For
})
class SecurityIntegrationTest {

    private static final String ADMIN = "/api/admin/dead-letters";

    @Autowired TestRestTemplate http;

    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }

    private TestRestTemplate metrics() {
        return http.withBasicAuth("prometheus", "metrics-change-me");
    }

    @Test
    void adminApiNeedsTheOpsAccount() {
        ResponseEntity<String> anonymous = http.getForEntity(ADMIN, String.class);
        assertThat(anonymous.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(anonymous.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Basic");

        assertThat(http.withBasicAuth("ops", "wrong").getForEntity(ADMIN, String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(metrics().getForEntity(ADMIN, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(metrics().postForEntity("/api/admin/reconciliations/00000000-0000-0000-0000-000000000000/accept",
                null, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> asOps = ops().getForEntity(ADMIN, String.class);
        assertThat(asOps.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(asOps.getHeaders().get(HttpHeaders.SET_COOKIE)).isNull(); // stateless: no session to steal
    }

    @Test
    void metricsAccountMayOnlyReadPrometheusMetrics() {
        assertThat(http.getForEntity("/actuator/prometheus", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(metrics().getForEntity("/actuator/prometheus", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(metrics().getForEntity("/actuator/metrics", String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(ops().getForEntity("/actuator/prometheus", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ops().getForEntity("/actuator/metrics", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void probesFakesAndDemoPageStayOpen() {
        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.getForEntity("/actuator/info", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.getForEntity("/fake-psp/stats", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.getForEntity("/demo.html", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // --- merchant API: API key per merchant ---

    private static final Map<String, Object> ORDER = Map.of("amount", new BigDecimal("5.00"), "currency", "EUR",
            "customerEmail", "buyer@example.com");

    @Test
    void paymentApiNeedsAMerchantApiKey() {
        ResponseEntity<String> anonymous = http.postForEntity("/api/payments", ORDER, String.class);
        assertThat(anonymous.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(anonymous.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Bearer");
        assertThat(anonymous.getBody()).contains("Authorization: Bearer");

        var forged = new TestRestTemplate(new org.springframework.boot.web.client.RestTemplateBuilder()
                .rootUri(http.getRootUri()).defaultHeader("Authorization", "Bearer not-a-real-key"));
        assertThat(forged.postForEntity("/api/payments", ORDER, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.getForEntity("/api/payments/" + java.util.UUID.randomUUID(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void merchantComesFromTheKeyNotTheBody() {
        var created = TestMerchants.as(http, "m_sec").postForEntity("/api/payments", ORDER, Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody().get("merchantId")).isEqualTo("m_sec");

        var claimingOther = new java.util.HashMap<>(ORDER);
        claimingOther.put("merchantId", "m_other");
        var forgedBody = TestMerchants.as(http, "m_sec").postForEntity("/api/payments", claimingOther, Map.class);
        assertThat(forgedBody.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forgedBody.getBody().get("detail")).isEqualTo("merchantId does not match your API key");
    }

    @Test
    void merchantSeesOnlyItsOwnPaymentsAndOpsSeesAll() {
        var created = TestMerchants.as(http, "m_sec").postForEntity("/api/payments", ORDER, Map.class);
        String path = "/api/payments/" + created.getBody().get("id");

        assertThat(TestMerchants.as(http, "m_sec").getForEntity(path, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        // Another merchant: 404, as if it didn't exist (no leaking which ids are real).
        assertThat(TestMerchants.as(http, "m_other").getForEntity(path, String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(TestMerchants.as(http, "m_other").postForEntity(path + "/check-now", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // Support (ops) may read any payment and ask for a check, but can't create payments: it isn't a merchant.
        assertThat(ops().getForEntity(path, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ops().postForEntity("/api/payments", ORDER, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(metrics().getForEntity(path, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // --- failed authentications per client address (demo.auth-failure-limit: bursts of 20, then 5 per second) ---

    /** A client at {@code address}: the test app trusts 127.0.0.1 as a proxy, so X-Forwarded-For is believed. */
    private TestRestTemplate at(String address, String authorization) {
        var builder = new org.springframework.boot.web.client.RestTemplateBuilder().rootUri(http.getRootUri())
                .defaultHeader("X-Forwarded-For", address);
        if (authorization != null) {
            builder = builder.defaultHeader("Authorization", authorization);
        }
        return new TestRestTemplate(builder);
    }

    private double metric(String name, String... tags) {
        String body = metrics().getForObject("/actuator/prometheus", String.class);
        var m = java.util.regex.Pattern.compile("(?m)^" + name + "\\{([^}]*)} (\\S+)$").matcher(body);
        double sum = 0;
        while (m.find()) {
            String labels = m.group(1);
            if (java.util.Arrays.stream(tags).allMatch(labels::contains)) {
                sum += Double.parseDouble(m.group(2));
            }
        }
        return sum;
    }

    @Test
    void anAddressSendingBadKeysIsSlowedDownButAWorkingKeyStillGetsIn() {
        String address = "203.0.113.7";
        var working = at(address, "Bearer test-key-m_sec");
        var guessing = at(address, "Bearer guess-1234");
        var anonymous = at(address, null);
        assertThat(working.getForEntity("/api/payments", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        double unknownBefore = metric("api_auth_failed_total", "reason=\"unknown_key\"");
        double throttledBefore = metric("api_auth_throttled_total");

        int unauthorized = 0;
        ResponseEntity<String> refused = null;
        for (int i = 0; i < 40 && refused == null; i++) {
            var answer = (i % 2 == 0 ? guessing : anonymous).getForEntity("/api/payments", String.class);
            if (answer.getStatusCode() == HttpStatus.UNAUTHORIZED) {
                unauthorized++;
            } else {
                refused = answer;
            }
        }
        // 20 at once, plus whatever refilled at 5 per second while the requests ran.
        assertThat(unauthorized).isBetween(20, 30);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refused.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(refused.getBody()).contains("without a valid API key from your address");

        // The merchant behind the same address isn't locked out: its key worked recently.
        assertThat(working.getForEntity("/api/payments", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        // Ops (Basic) aren't counted or limited here.
        assertThat(http.withBasicAuth("ops", "ops-change-me").getForEntity("/api/payments?merchantId=m_sec", String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        // Another address is unaffected: an ordinary 401.
        assertThat(at("203.0.113.8", "Bearer guess-1234").getForEntity("/api/payments", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(metric("api_auth_failed_total", "reason=\"unknown_key\"") - unknownBefore).isGreaterThanOrEqualTo(11);
        assertThat(metric("api_auth_failed_total", "reason=\"missing\"")).isGreaterThanOrEqualTo(10);
        assertThat(metric("api_auth_throttled_total") - throttledBefore).isGreaterThanOrEqualTo(1);
    }

    // --- wrong ops passwords per client address (demo.ops-login-limit: 10 at once, then one every 6 s) ---

    private TestRestTemplate at(String address, String user, String password) {
        return new TestRestTemplate(new org.springframework.boot.web.client.RestTemplateBuilder().rootUri(http.getRootUri())
                .defaultHeader("X-Forwarded-For", address)
                .basicAuthentication(user, password));
    }

    @Test
    void anAddressGuessingOpsPasswordsGets429ButTheRealOpsStillGetIn() {
        String address = "203.0.113.20";
        var ops = at(address, "ops", "ops-change-me");
        assertThat(ops.getForEntity(ADMIN, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        double failedBefore = metric("ops_login_failed_total", "username=\"ops\"");
        double otherBefore = metric("ops_login_failed_total", "username=\"other\"");

        for (int i = 0; i < 10; i++) {
            String user = i % 2 == 0 ? "ops" : "admin";
            assertThat(at(address, user, "guess-" + i).getForEntity(ADMIN, String.class).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        ResponseEntity<String> refused = at(address, "ops", "guess-10").getForEntity(ADMIN, String.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Integer.parseInt(refused.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))).isBetween(1, 6);
        assertThat(refused.getBody()).contains("Too many wrong passwords from your address");
        // The same limit covers support calls on the payment API, and the metrics account.
        assertThat(at(address, "ops", "guess-11").getForEntity("/api/payments?merchantId=m_sec", String.class)
                .getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(at(address, "prometheus", "guess-12").getForEntity("/actuator/prometheus", String.class)
                .getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // Credentials that worked recently still get in from the limited address; nobody else is held up.
        assertThat(ops.getForEntity(ADMIN, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ops.getForEntity("/api/payments?merchantId=m_sec", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(at("203.0.113.21", "ops", "guess").getForEntity(ADMIN, String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(metrics().getForEntity("/actuator/prometheus", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(metric("ops_login_failed_total", "username=\"ops\"") - failedBefore).isEqualTo(6); // 5 + other address
        assertThat(metric("ops_login_failed_total", "username=\"other\"") - otherBefore).isEqualTo(5); // "admin"
        assertThat(metric("ops_login_throttled_total")).isGreaterThanOrEqualTo(3);
    }
}

