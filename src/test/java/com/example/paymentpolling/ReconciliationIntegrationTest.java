package com.example.paymentpolling;

import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.audit.AuditAction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.merchant.FakeMerchantController;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.reconciliation.Reconciliation;
import com.example.paymentpolling.reconciliation.ReconciliationRepository;
import com.example.paymentpolling.reconciliation.ReconciliationStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;

/**
 * Expiry, then reconciliation, then an ops decision, over real HTTP and Postgres, with seconds instead of
 * minutes: polling gives up after 1 s, the fake provider settles .98 payments after 3 s, and reconciliation
 * keeps checking for 4 s.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18083", // each test class with its own settings keeps its own app (and port) alive
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-late-settle=3s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
        "demo.polling.max-interval=300ms",
        "demo.polling.timeout=1s",
        "demo.reconciliation.sweep-interval=300ms",
        "demo.reconciliation.initial-interval=300ms",
        "demo.reconciliation.max-interval=500ms",
        "demo.reconciliation.window=4s",
})
@ExtendWith(OutputCaptureExtension.class)
class ReconciliationIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired AuditTrail audit;

    /** The payment API as merchant m_rec (its API key). */
    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_rec");
    }
    @Autowired PaymentRepository payments;
    @Autowired ReconciliationRepository reconciliations;
    @Autowired FakeMerchantController merchant;

    @Test
    void lateSuccessIsFlaggedAndAcceptingItMarksSucceededAndNotifies(CapturedOutput output) {
        UUID id = create("10.98"); // fake provider: SUCCEEDED, but only after our polling gave up

        await().atMost(Duration.ofSeconds(20)).until(() -> payments.findById(id).orElseThrow().getStatus() == PaymentStatus.EXPIRED);
        Reconciliation r = awaitReconciliation(id, ReconciliationStatus.NEEDS_ACTION);
        assertThat(r.getProviderStatus()).isEqualTo("SUCCEEDED");
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.EXPIRED); // nothing changed yet

        assertThat(post("/api/admin/reconciliations/" + id + "/accept", null).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        awaitReconciliation(id, ReconciliationStatus.ACCEPTED);
        // Audit: who decided, in the database and in the log.
        assertThat(audit.find(new AuditTrail.Query(null, id, null, null, null, null), 10, null).items())
                .singleElement().satisfies(e -> {
                    assertThat(e.action()).isEqualTo(AuditAction.LATE_SUCCESS_ACCEPTED);
                    assertThat(e.actor()).isEqualTo("ops");
                    assertThat(e.merchantId()).isEqualTo("m_rec");
                });
        assertThat(output).contains("ops user ops LATE_SUCCESS_ACCEPTED merchant=m_rec payment=" + id);
        var payment = payments.findById(id).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(payment.getFinalizedBy()).isEqualTo("reconcile-" + id);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(merchant.list())
                .extracting(MerchantNotification::eventId).contains(id + ":EXPIRED", id + ":SUCCEEDED"));

        // Decided once: a second accept is refused.
        assertThat(post("/api/admin/reconciliations/" + id + "/accept", null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void neverSettledNeedsAPersonAndCanOnlyBeResolvedWithANote() {
        UUID id = create("10.99"); // fake provider never settles it

        Reconciliation r = awaitReconciliation(id, ReconciliationStatus.NEEDS_ACTION);
        assertThat(r.getProviderStatus()).isIn("PROCESSING", "REQUIRES_ACTION");

        var accept = post("/api/admin/reconciliations/" + id + "/accept", null);
        assertThat(accept.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(accept.getBody()).containsKey("detail"); // says why
        assertThat(post("/api/admin/reconciliations/" + id + "/resolve", Map.of("note", " ")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(post("/api/admin/reconciliations/" + id + "/resolve", Map.of("note", "cancelled at provider")).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        Reconciliation resolved = awaitReconciliation(id, ReconciliationStatus.RESOLVED);
        assertThat(resolved.getResolutionNote()).isEqualTo("cancelled at provider");
        // Only the resolve is in the audit trail: the refused accept and blank note changed nothing.
        assertThat(audit.find(new AuditTrail.Query(null, id, null, null, null, null), 10, null).items())
                .singleElement().satisfies(e -> {
                    assertThat(e.action()).isEqualTo(AuditAction.RECONCILIATION_RESOLVED);
                    assertThat(e.details()).containsEntry("note", "cancelled at provider");
                });
        assertThat(resolved.getClosedAt()).isNotNull();
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.EXPIRED);
    }

    @Test
    void unknownPaymentIsNotFound() {
        assertThat(http.withBasicAuth("ops", "ops-change-me").getForEntity("/api/admin/reconciliations/" + UUID.randomUUID(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    private Reconciliation awaitReconciliation(UUID id, ReconciliationStatus status) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).until(() ->
                reconciliations.findById(id).map(r -> r.getStatus() == status).orElse(false));
        return reconciliations.findById(id).orElseThrow();
    }

    @SuppressWarnings("rawtypes")
    private org.springframework.http.ResponseEntity<Map> post(String path, Object body) {
        return http.withBasicAuth("ops", "ops-change-me").postForEntity(path, body, Map.class);
    }

    private UUID create(String amount) {
        var res = shop().postForEntity("/api/payments", Map.of("merchantId", "m_rec", "amount", new BigDecimal(amount),
                "currency", "EUR", "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
