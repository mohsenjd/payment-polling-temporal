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
}
