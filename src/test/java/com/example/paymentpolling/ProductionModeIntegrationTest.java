package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.paymentpolling.config.ProductionReadiness;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * In production mode the demo page and the built-in fake provider and merchant answer nobody, ops included, while the
 * payment API and health stay up. (The startup check is mocked: the test database has the published test keys, which
 * it would rightly refuse; ProductionReadinessTest covers it.)
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"demo.production=true", "spring.temporal.test-server.enabled=true"})
class ProductionModeIntegrationTest {

    @Autowired TestRestTemplate http;
    @MockitoBean ProductionReadiness readiness;

    @Test
    void demoSurfacesAreGoneButTheApiWorks() {
        for (String path : new String[] {"/demo.html", "/fake-psp/payments/abc", "/fake-merchant/webhook"}) {
            assertThat(http.getForEntity(path, String.class).getStatusCode()).as(path).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
            assertThat(http.withBasicAuth("ops", "ops-change-me").getForEntity(path, String.class).getStatusCode())
                    .as(path + " as ops").isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(TestMerchants.as(http, "m_other").getForEntity("/api/payments", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
