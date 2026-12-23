package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import java.math.BigDecimal;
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
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Merchants' daily statements over real HTTP. Payments settle at once here; .95 settles 0.50 short, .96 is charged
 * back at once. The report is reconciled today and then filed under yesterday, run after the day ended, so it counts
 * as a finished day: only those have statements.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18087",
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
        "demo.settlement.daily-run=false",
})
class StatementIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired PaymentRepository payments;
    @Autowired JdbcClient jdbc;

    private final LocalDate today = LocalDate.now(ZoneOffset.UTC);
    private final LocalDate yesterday = today.minusDays(1);

    @Test
    @SuppressWarnings("unchecked")
    void aMerchantGetsWhatSettledForItOnAFinishedDay() {
        UUID paid = succeeded("m_stmt_a", "30.00", "=1+2,\"order7\""); // a key a spreadsheet would run as a formula
        UUID refund = refund("m_stmt_a", paid, "5.00");
        UUID charged = succeeded("m_stmt_a", "40.96", null);
        UUID shortPaid = succeeded("m_stmt_a", "20.95", null);       // the provider settles 20.45
        UUID other = succeeded("m_stmt_b", "12.00", null);

        // Today isn't over: no statement yet, and the answer says when to come back.
        ResponseEntity<Map> early = as("m_stmt_a").getForEntity("/api/statements/" + today, Map.class);
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(Long.parseLong(early.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))).isPositive();
        assertThat((String) early.getBody().get("detail")).contains("once the day has ended");

        reconcileAsYesterday();

        Map<String, Object> s = as("m_stmt_a").getForObject("/api/statements/" + yesterday, Map.class);
        assertThat(s).containsEntry("merchantId", "m_stmt_a").containsEntry("date", yesterday.toString());
        assertThat(s.get("reconciledAt")).isNotNull();
        List<Map<String, Object>> items = (List<Map<String, Object>>) s.get("items");
        assertThat(items).extracting(i -> i.get("type") + " " + i.get("amount")).containsExactlyInAnyOrder(
                "PAYMENT 30.0", "REFUND 5.0", "PAYMENT 40.96", "CHARGEBACK 40.96", "PAYMENT 20.45"); // not m_stmt_b's
        assertThat(items).filteredOn(i -> "REFUND".equals(i.get("type"))).singleElement().satisfies(i -> assertThat(i)
                .containsEntry("refundId", refund.toString()).containsEntry("paymentId", paid.toString())
                .containsEntry("idempotencyKey", "=1+2,\"order7\""));
        assertThat(items).filteredOn(i -> "CHARGEBACK".equals(i.get("type"))).singleElement()
                .satisfies(i -> assertThat(i).containsEntry("paymentId", charged.toString()));
        assertThat(items).extracting(i -> i.get("paymentId")).doesNotContain(other.toString()).contains(shortPaid.toString());
        assertThat((List<Map<String, Object>>) s.get("totals")).singleElement().satisfies(t -> assertThat(t)
                .containsEntry("currency", "EUR")
                .containsEntry("paymentCount", 3).containsEntry("payments", 91.41) // 30 + 40.96 + 20.45, as settled
                .containsEntry("refundCount", 1).containsEntry("refunds", 5.0)
                .containsEntry("chargebackCount", 1).containsEntry("chargebacks", 40.96)
                .containsEntry("net", 45.45));

        Map<String, Object> b = as("m_stmt_b").getForObject("/api/statements/" + yesterday, Map.class);
        assertThat((List<Map<String, Object>>) b.get("items")).singleElement()
                .satisfies(i -> assertThat(i).containsEntry("paymentId", other.toString()).containsEntry("amount", 12.0));

        // CSV for the spreadsheet: signed amounts that sum to the net, the merchant's key defused and quoted.
        ResponseEntity<String> csv = as("m_stmt_a").exchange("/api/statements/" + yesterday, HttpMethod.GET,
                accept("text/csv"), String.class);
        assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(csv.getHeaders().getContentType().toString()).startsWith("text/csv");
        assertThat(csv.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .isEqualTo("attachment; filename=\"statement-m_stmt_a-" + yesterday + ".csv\"");
        List<String> rows = csv.getBody().lines().toList();
        assertThat(rows).hasSize(6).first().isEqualTo("type,settled_at,reference,payment_id,refund_id,idempotency_key,amount,currency");
        assertThat(rows).anySatisfy(r -> assertThat(r).startsWith("REFUND,").contains(",\"'=1+2,\"\"order7\"\"\",").endsWith(",-5.00,EUR"));
        assertThat(rows).anySatisfy(r -> assertThat(r).startsWith("CHARGEBACK,").endsWith(",-40.96,EUR"));
        assertThat(rows.stream().skip(1).map(r -> new BigDecimal(r.split(",")[r.split(",").length - 2]))
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("45.45");

        // Ops read any merchant's; the same statement.
        Map<String, Object> viaOps = ops().getForObject("/api/admin/statements/m_stmt_a/" + yesterday, Map.class);
        assertThat(viaOps.get("totals")).isEqualTo(s.get("totals"));
        assertThat(ops().exchange("/api/admin/statements/m_stmt_b/" + yesterday, HttpMethod.GET, accept("text/csv"),
                String.class).getBody()).contains(other.toString());
    }

    @Test
    void onlyFinishedReconciledDaysAndOnlyYourOwn() {
        LocalDate longAgo = today.minusDays(30); // over, but never reconciled
        ResponseEntity<Map> notRun = as("m_stmt_a").getForEntity("/api/statements/" + longAgo, Map.class);
        assertThat(notRun.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(notRun.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("600"); // the sweep interval
        assertThat(as("m_stmt_a").getForEntity("/api/statements/" + today.plusDays(3), String.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(as("m_stmt_a").getForEntity("/api/statements/yesterday", String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(http.getForEntity("/api/statements/" + longAgo, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(ops().getForEntity("/api/statements/" + longAgo, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(as("m_stmt_a").getForEntity("/api/admin/statements/m_stmt_b/" + longAgo, String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(ops().getForEntity("/api/admin/statements/m_nobody/" + longAgo, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    /** Reconciles today's report so far, then files it under yesterday with the run after that day: a finished day. */
    private void reconcileAsYesterday() {
        Instant before = Instant.now();
        assertThat(ops().postForEntity("/api/admin/settlements/" + today + "/run", null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).until(() ->
                jdbc.sql("select status, completed_at from settlement_runs where settlement_date = ?").param(today)
                        .query((rs, row) -> rs.getString("status").equals("COMPLETED")
                                && !rs.getTimestamp("completed_at").toInstant().isBefore(before)).optional().orElse(false));
        jdbc.sql("update settlement_lines set settlement_date = ? where settlement_date = ?").params(yesterday, today).update();
        jdbc.sql("update settlement_runs set settlement_date = ? where settlement_date = ?").params(yesterday, today).update();
    }

    private TestRestTemplate as(String merchant) {
        return TestMerchants.as(http, merchant);
    }

    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }

    private static HttpEntity<Void> accept(String type) {
        HttpHeaders h = new HttpHeaders();
        h.set(HttpHeaders.ACCEPT, type);
        return new HttpEntity<>(h);
    }

    @SuppressWarnings("unchecked")
    private UUID succeeded(String merchant, String amount, String idempotencyKey) {
        HttpHeaders h = new HttpHeaders();
        if (idempotencyKey != null) {
            h.set("Idempotency-Key", idempotencyKey);
        }
        var res = as(merchant).postForEntity("/api/payments", new HttpEntity<>(Map.of("amount", new BigDecimal(amount),
                "currency", "EUR", "customerEmail", "buyer@example.com"), h), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) res.getBody().get("id"));
        await().atMost(Duration.ofSeconds(30)).until(() -> payments.findById(id).orElseThrow().getStatus() == PaymentStatus.SUCCEEDED);
        return id;
    }

    @SuppressWarnings("unchecked")
    private UUID refund(String merchant, UUID paymentId, String amount) {
        var res = as(merchant).postForEntity("/api/payments/" + paymentId + "/refunds", Map.of("amount", new BigDecimal(amount)), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) res.getBody().get("id"));
        await().atMost(Duration.ofSeconds(30)).until(() -> "SUCCEEDED".equals(
                jdbc.sql("select status from refunds where id = ?").param(id).query(String.class).single()));
        return id;
    }
}
