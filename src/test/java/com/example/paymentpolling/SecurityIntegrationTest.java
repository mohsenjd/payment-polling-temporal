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
    void probesAndMerchantApiStayOpen() {
        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.getForEntity("/actuator/info", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        // No credentials and no CSRF token: merchants' server-to-server calls must still work.
        var created = http.postForEntity("/api/payments", Map.of("merchantId", "m_sec", "amount", new BigDecimal("5.00"),
                "currency", "EUR", "customerEmail", "buyer@example.com"), Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(http.getForEntity("/fake-psp/stats", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.getForEntity("/demo.html", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
