package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import java.math.BigDecimal;
import java.sql.Timestamp;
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
 * Today's settlement report, from the fake provider, checked against our records over real HTTP and Postgres.
 * Payments settle at once; .95 settles 0.50 short, .96 is charged back at once. A few records are then made wrong
 * on purpose, as a bug or a lost update would.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18085",
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.psp.fake-refund-settle-min=0s",
        "demo.psp.fake-refund-settle-max=0s",
        "demo.psp.fake-chargeback-after=0s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
        "demo.settlement.daily-run=false", // only the runs this test starts
})
class SettlementIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired PaymentRepository payments;
    @Autowired JdbcClient jdbc;
    @Autowired AuditTrail audit;
    @Autowired com.example.paymentpolling.settlement.SettlementStore store;

    private final LocalDate today = LocalDate.now(ZoneOffset.UTC);

    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_settle");
    }

    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDaysReportIsCheckedBothWaysAndAReRunClearsWhatWasFixed() {
        UUID matched = succeeded("30.00");
        UUID refundId = refund(matched, "5.00");
        UUID short_ = succeeded("20.95");          // provider settles 20.45
        UUID chargedBack = succeeded("40.96");     // then a chargeback
        UUID markedFailed = succeeded("50.00");    // we'll "lose" its success
        jdbc.sql("update payments set status = 'FAILED', failure_reason = 'bug' where id = ?").param(markedFailed).update();
        UUID declined = create("60.13");           // the provider declines it...
        await().atMost(Duration.ofSeconds(30)).until(() -> payments.findById(declined).orElseThrow().getStatus() == PaymentStatus.FAILED);
        jdbc.sql("update payments set status = 'SUCCEEDED', failure_reason = null where id = ?").param(declined).update(); // ...we say paid
        String stranger = UUID.randomUUID().toString(); // a payment only the provider knows
        jdbc.sql("""
                insert into fake_psp_payments (reference, idempotency_key, client_reference, amount, currency, created_at,
                                               settles_at, final_status, lost)
                values ('psp_stranger', ?, ?, 7.00, 'EUR', now(), now(), 'SUCCEEDED', false)""").params(stranger, stranger).update();

        assertThat(ops().getForEntity("/api/admin/settlements/" + today, Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Map<String, Object> run = runDay();

        assertThat(run).containsEntry("status", "COMPLETED").containsEntry("lines", 7) // 5 payments, 1 refund, 1 chargeback
                .containsEntry("matched", 3)    // the 30.00 payment, its refund, the charged-back payment's settlement
                .containsEntry("discrepancies", 5);
        Map<String, Object> found = byReference(open());
        assertThat(found).hasSize(5);
        assertThat(found.get(ref(short_))).asString().contains("AMOUNT_MISMATCH", "SUCCEEDED 20.95 EUR", "settled 20.45 EUR");
        assertThat(found.get("cb_" + ref(chargedBack).substring(4))).asString().contains("CHARGEBACK", "chargeback 40.96 EUR");
        assertThat(found.get(ref(markedFailed))).asString().contains("PAID_NOT_SUCCEEDED", "FAILED");
        assertThat(found.get(declined.toString())).asString().contains("PAYMENT_MISSING_FROM_REPORT");
        assertThat(found.get("psp_stranger")).asString().contains("UNKNOWN_PAYMENT", stranger);
        assertThat(found.toString()).doesNotContain(refundId.toString(), ref(matched));

        // The day's totals: what moved, per line type and currency.
        var day = ops().getForObject("/api/admin/settlements/" + today, Map.class);
        assertThat((List<Map<String, Object>>) day.get("totals")).anySatisfy(t -> assertThat(t)
                .containsEntry("type", "PAYMENT").containsEntry("count", 5).containsEntry("amount", 148.41)); // 30 + 20.45 + 40.96 + 50 + 7

        // Fix one record and resolve another; a re-run clears the fixed one, keeps the resolved one resolved.
        jdbc.sql("update payments set status = 'SUCCEEDED', failure_reason = null where id = ?").param(markedFailed).update();
        String chargebackId = id(open(), "CHARGEBACK");
        var noNote = ops().postForEntity("/api/admin/settlements/discrepancies/" + chargebackId + "/resolve", Map.of(), Map.class);
        assertThat(noNote.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var resolved = ops().postForObject("/api/admin/settlements/discrepancies/" + chargebackId + "/resolve",
                Map.of("note", "disputed with the card network, case 77"), Map.class);
        assertThat(resolved).containsEntry("status", "RESOLVED").containsEntry("resolvedBy", "ops user ops");
        assertThat(ops().postForEntity("/api/admin/settlements/discrepancies/" + chargebackId + "/resolve",
                Map.of("note", "again"), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(audit.find(new AuditTrail.Query(null, chargedBack, null, AuditAction.SETTLEMENT_DISCREPANCY_RESOLVED, null, null), 5, null).items())
                .singleElement().satisfies(e -> assertThat(e.details()).containsEntry("note", "disputed with the card network, case 77"));

        Map<String, Object> rerun = runDay();
        assertThat(rerun).containsEntry("matched", 4).containsEntry("discrepancies", 4); // the resolved chargeback is still found
        assertThat(byReference(open()).keySet()).containsExactlyInAnyOrder(ref(short_), declined.toString(), "psp_stranger");
        var cleared = (List<Map<String, Object>>) (List<?>) ops().getForObject(
                "/api/admin/settlements/discrepancies?status=CLEARED&date=" + today, List.class);
        assertThat(cleared).singleElement().satisfies(d -> assertThat(d).containsEntry("kind", "PAID_NOT_SUCCEEDED")
                .containsEntry("resolvedBy", "settlement re-run"));
        assertThat((List<?>) ops().getForObject("/api/admin/settlements/discrepancies?status=RESOLVED", List.class)).hasSize(1);
    }

    @Test
    void aDayCountsAsReconciledOnlyWhenItWasRunAfterItEnded() {
        runDay(); // today, so far
        assertThat(store.reconciled(today)).isFalse(); // so tomorrow's sweep still runs the whole day
        assertThat(store.latestReconciled()).isEmpty();

        LocalDate yesterday = today.minusDays(1);
        assertThat(ops().postForEntity("/api/admin/settlements/" + yesterday + "/run", null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        await().atMost(Duration.ofSeconds(30)).until(() -> store.reconciled(yesterday));
        assertThat(store.latestReconciled()).contains(yesterday); // the metric SettlementNotReconciled watches
    }

    @Test
    void onlyOpsAndNoFutureDays() {
        assertThat(shop().getForEntity("/api/admin/settlements", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.withBasicAuth("prometheus", "metrics-change-me").getForEntity("/api/admin/settlements", String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ops().postForEntity("/api/admin/settlements/" + today.plusDays(1) + "/run", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(ops().getForEntity("/api/admin/settlements/discrepancies?status=WHATEVER", String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    /** Starts today's run and waits for it to complete (a new run id each time). */
    @SuppressWarnings("unchecked")
    private Map<String, Object> runDay() {
        Instant before = Instant.now();
        var started = ops().postForEntity("/api/admin/settlements/" + today + "/run", null, Map.class);
        assertThat(started.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).until(() -> {
            var r = jdbc.sql("select status, started_at from settlement_runs where settlement_date = ?").param(today)
                    .query((rs, row) -> rs.getString("status").equals("COMPLETED")
                            && !rs.getTimestamp("started_at").toInstant().isBefore(before.minusSeconds(1))).optional();
            return r.orElse(false);
        });
        return (Map<String, Object>) ops().getForObject("/api/admin/settlements/" + today, Map.class).get("run");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> open() {
        return (List<Map<String, Object>>) (List<?>) ops().getForObject("/api/admin/settlements/discrepancies?status=OPEN&date=" + today, List.class);
    }

    private static Map<String, Object> byReference(List<Map<String, Object>> discrepancies) {
        return discrepancies.stream().collect(java.util.stream.Collectors.toMap(d -> (String) d.get("reference"), d -> (Object) d));
    }

    private static String id(List<Map<String, Object>> discrepancies, String kind) {
        return discrepancies.stream().filter(d -> kind.equals(d.get("kind"))).map(d -> (String) d.get("id")).findFirst().orElseThrow();
    }

    private String ref(UUID paymentId) {
        return payments.findById(paymentId).orElseThrow().getPspReference();
    }

    private UUID succeeded(String amount) {
        UUID id = create(amount);
        await().atMost(Duration.ofSeconds(30)).until(() -> payments.findById(id).orElseThrow().getStatus() == PaymentStatus.SUCCEEDED);
        return id;
    }

    @SuppressWarnings("unchecked")
    private UUID refund(UUID paymentId, String amount) {
        var res = shop().postForEntity("/api/payments/" + paymentId + "/refunds", Map.of("amount", new BigDecimal(amount)), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) res.getBody().get("id"));
        await().atMost(Duration.ofSeconds(30)).until(() -> "SUCCEEDED".equals(
                jdbc.sql("select status from refunds where id = ?").param(id).query(String.class).single()));
        return id;
    }

    private UUID create(String amount) {
        var res = shop().postForEntity("/api/payments", Map.of("amount", new BigDecimal(amount), "currency", "EUR",
                "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
