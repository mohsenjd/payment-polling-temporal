package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.psp.FakePspController;
import com.example.paymentpolling.workflow.PspSyncWorkflow;
import io.temporal.client.WorkflowClient;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;

/**
 * Bulk mode end to end: many payments are settled through the provider's changes feed with
 * zero per-payment status calls. The fallback poll is pushed far out so it can't be what finished them.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18081",
        "spring.temporal.test-server.enabled=true",
        "demo.polling.mode=bulk",
        "demo.polling.bulk.page-size=5",                 // force several pages per pass
        "demo.polling.bulk.fallback.first-poll-delay=2h",
        "demo.polling.timeout=24h",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.merchant.fake-failure-rate=0",
})
class BulkPollingIntegrationTest {

    @Autowired TestRestTemplate http;

    /** The payment API as merchant m_bulk (its API key). */
    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_bulk");
    }
    @Autowired PaymentRepository payments;
    @Autowired FakePspController psp;
    @Autowired WorkflowClient workflowClient;

    @Test
    void paymentsSettleThroughChangesFeedWithoutPerPaymentPolling() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ids.add(create(i == 0 ? "10.13" : "20.00"));
        }

        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
                assertThat(ids).allSatisfy(id ->
                        assertThat(payments.findById(id).orElseThrow().getStatus()).isNotEqualTo(PaymentStatus.PENDING)));

        assertThat(payments.findById(ids.get(0)).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(ids.subList(1, ids.size())).allSatisfy(id ->
                assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED));

        Map<String, Long> calls = psp.stats();
        assertThat(calls.getOrDefault("status", 0L)).as("per-payment status calls").isZero();
        assertThat(calls.get("changes")).as("changes feed calls").isPositive();

        var sync = workflowClient.newWorkflowStub(PspSyncWorkflow.class, PspSyncWorkflow.WORKFLOW_ID).status();
        assertThat(sync.signalled()).isGreaterThanOrEqualTo(12);
        assertThat(sync.pages()).isGreaterThan(sync.passes()); // paging was exercised
    }

    private UUID create(String amount) {
        var res = shop().postForEntity("/api/payments", Map.of("merchantId", "m_bulk", "amount", new BigDecimal(amount),
                "currency", "EUR", "customerEmail", "buyer@example.com"), Map.class);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
