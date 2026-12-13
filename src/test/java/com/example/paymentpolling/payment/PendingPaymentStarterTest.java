package com.example.paymentpolling.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.example.paymentpolling.TestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * A payment saved without a workflow (as if Temporal was down at create time) gets its workflow
 * started by the recovery job, and running the job again does not start a second one.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {
        "spring.temporal.test-server.enabled=true",
        "demo.starter.grace=0s",
        "demo.starter.interval=1h", // run it manually in the test
        // No web server here, so the default URL would be localhost:8080: a dev app running there would get real
        // payments from this test (the settlement report found six). Nothing listens on port 1.
        "demo.psp.base-url=http://localhost:1/fake-psp"
})
class PendingPaymentStarterTest {

    @Autowired PaymentRepository payments;
    @Autowired PaymentService service;
    @Autowired PendingPaymentStarter starter;

    @Test
    void startsWorkflowForOrphanedPaymentExactlyOnce() {
        Payment orphan = payments.save(new Payment("m_1", new BigDecimal("12.00"), "EUR", "a@example.com",
                "http://localhost/unused"));

        starter.startMissingWorkflows();

        // A second start attempt must be rejected as "already running".
        assertThat(service.startTracking(orphan)).isFalse();
        starter.startMissingWorkflows(); // no exception, no duplicate
    }
}
