package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/** The audit trail: what gets recorded, with whom and what; that it's queryable, transactional and append-only. */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18084",                              // same settings as RefundIntegrationTest: one shared app
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.psp.fake-refund-settle-min=0s",
        "demo.psp.fake-refund-settle-max=0s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
})
class AuditTrailIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired PaymentRepository payments;
    @Autowired AuditTrail trail;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    private TestRestTemplate shop() {
        return TestMerchants.as(http, "m_audit");
    }

    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }

    @Test
    @SuppressWarnings("unchecked")
    void refundsCancelsAndKeyChangesAreRecordedWithWhoAndWhat() {
        UUID paid = create("30.00");
        await().atMost(Duration.ofSeconds(30)).until(() -> payments.findById(paid).orElseThrow().getStatus() == PaymentStatus.SUCCEEDED);
        var headers = new HttpHeaders();
        headers.set("Idempotency-Key", "audit-refund-1");
        var body = new HttpEntity<>(Map.of("amount", 12, "reason", "damaged"), headers);
        UUID refundId = UUID.fromString((String) shop().postForObject("/api/payments/" + paid + "/refunds", body, Map.class).get("id"));
        shop().postForObject("/api/payments/" + paid + "/refunds", body, Map.class); // idempotent replay: not a new action
        ops().postForObject("/api/payments/" + paid + "/refunds", Map.of("amount", 1), Map.class);

        UUID pending = create("40.99"); // never settles
        assertThat(shop().postForEntity("/api/payments/" + pending + "/cancel", null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(shop().postForEntity("/api/payments/" + paid + "/cancel", null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT); // refused: nothing happened, nothing recorded

        String keys = "/api/admin/merchants/m_audit/keys";
        String keyId = (String) ((Map<?, ?>) ops().postForObject(keys, Map.of("name", "Second"), Map.class).get("keyInfo")).get("id");
        String newKey = (String) ops().postForObject(keys, Map.of("name", "Third"), Map.class).get("key");
        ops().postForObject(keys + "/" + keyId + "/revoke", Map.of("graceMinutes", 30, "reason", "rotation"), Map.class);

        List<Map<String, Object>> events = audit("merchantId=m_audit");
        assertThat(events).extracting(e -> e.get("action")).containsExactly( // newest first
                "API_KEY_REVOKED", "API_KEY_CREATED", "API_KEY_CREATED", "PAYMENT_CANCEL_REQUESTED", "REFUND_REQUESTED", "REFUND_REQUESTED");

        Map<String, Object> merchantRefund = events.get(5);
        assertThat(merchantRefund).containsEntry("actorType", "MERCHANT").containsEntry("actor", "m_audit")
                .containsEntry("paymentId", paid.toString()).containsEntry("refundId", refundId.toString());
        assertThat(merchantRefund.get("details")).isEqualTo(Map.of("amount", "12.00", "currency", "EUR", "reason", "damaged"));
        assertThat(events.get(4)).containsEntry("actorType", "OPS").containsEntry("actor", "ops");
        assertThat(events.get(3)).containsEntry("actor", "m_audit").containsEntry("paymentId", pending.toString());
        assertThat(events.get(0)).containsEntry("subjectId", keyId);
        assertThat((Map<String, Object>) events.get(0).get("details")).containsEntry("graceMinutes", 30).containsEntry("reason", "rotation");
        assertThat(events.toString()).doesNotContain(newKey); // the key itself is never recorded

        // Filters combine.
        assertThat(audit("paymentId=" + paid)).hasSize(2);
        assertThat(audit("merchantId=m_audit&actor=ops")).extracting(e -> e.get("action"))
                .containsExactly("API_KEY_REVOKED", "API_KEY_CREATED", "API_KEY_CREATED", "REFUND_REQUESTED");
        assertThat(audit("merchantId=m_audit&action=PAYMENT_CANCEL_REQUESTED")).hasSize(1);
        assertThat(audit("merchantId=m_audit&from=" + Instant.now().plusSeconds(60))).isEmpty();

        // The merchant reads the same refunds itself: support's shows as "support", and no key events.
        var own = (List<Map<String, Object>>) shop().getForObject("/api/audit?paymentId=" + paid, Map.class).get("items");
        assertThat(own).extracting(e -> e.get("actor")).containsExactly("support", "m_audit");
        assertThat(own.get(1).get("details")).isEqualTo(Map.of("amount", "12.00", "currency", "EUR", "reason", "damaged"));
        var all = (List<Map<String, Object>>) shop().getForObject("/api/audit", Map.class).get("items");
        assertThat(all).extracting(e -> e.get("action")).doesNotContain("API_KEY_CREATED", "API_KEY_REVOKED");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aMerchantSeesOnlyItsOwnEventsAndNotOpsInternals() {
        UUID paymentA = UUID.randomUUID();
        UUID paymentB = UUID.randomUUID();
        Actor merchantA = new Actor(Actor.Type.MERCHANT, "m_audit_a");
        Actor support = new Actor(Actor.Type.OPS, "alice");
        tx.executeWithoutResult(s -> {
            trail.record(AuditEvent.of(merchantA, AuditAction.REFUND_REQUESTED).merchant("m_audit_a").payment(paymentA)
                    .detail("amount", "5.00").detail("currency", "EUR").detail("reason", "late delivery"));
            trail.record(AuditEvent.of(support, AuditAction.RECONCILIATION_RESOLVED).merchant("m_audit_a").payment(paymentA)
                    .detail("note", "internal: called the bank, ticket 4711"));
            trail.record(AuditEvent.of(support, AuditAction.API_KEY_CREATED).merchant("m_audit_a").subject("k1"));
            trail.record(AuditEvent.of(support, AuditAction.DEAD_LETTER_RESOLVED).merchant("m_audit_a").payment(paymentA));
            trail.record(AuditEvent.of(new Actor(Actor.Type.MERCHANT, "m_audit_b"), AuditAction.REFUND_REQUESTED)
                    .merchant("m_audit_b").payment(paymentB).detail("amount", "9.00"));
        });
        TestRestTemplate a = TestMerchants.as(http, "m_audit_a");

        var items = (List<Map<String, Object>>) a.getForObject("/api/audit", Map.class).get("items");
        assertThat(items).extracting(e -> e.get("action")).containsExactly("RECONCILIATION_RESOLVED", "REFUND_REQUESTED");
        assertThat(items.get(0)).containsEntry("actorType", "OPS").containsEntry("actor", "support")
                .containsEntry("paymentId", paymentA.toString()).containsEntry("details", Map.of()); // no internal note
        assertThat(items.get(1)).containsEntry("actor", "m_audit_a")
                .containsEntry("details", Map.of("amount", "5.00", "currency", "EUR", "reason", "late delivery"));
        assertThat(items.toString()).doesNotContain("alice", "4711", "m_audit_b");

        // Another merchant's payment is just empty; filters and paging work as for ops.
        assertThat((List<?>) a.getForObject("/api/audit?paymentId=" + paymentB, Map.class).get("items")).isEmpty();
        assertThat((List<?>) a.getForObject("/api/audit?action=REFUND_REQUESTED", Map.class).get("items")).hasSize(1);
        Map<?, ?> first = a.getForObject("/api/audit?limit=1", Map.class);
        Map<?, ?> second = a.getForObject("/api/audit?limit=1&cursor=" + first.get("nextCursor"), Map.class);
        assertThat(List.of(first, second)).flatExtracting(p -> ((List<Map<String, Object>>) p.get("items")).stream()
                .map(e -> e.get("action")).toList()).containsExactly("RECONCILIATION_RESOLVED", "REFUND_REQUESTED");
        assertThat(second.get("nextCursor")).isNull();

        var hidden = a.getForEntity("/api/audit?action=API_KEY_CREATED", Map.class);
        assertThat(hidden.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) hidden.getBody().get("detail")).contains("REFUND_REQUESTED");
        assertThat(a.getForEntity("/api/audit?limit=101", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @SuppressWarnings("unchecked")
    void pagesNewestFirstWithACursor() {
        Actor actor = new Actor(Actor.Type.OPS, "pager");
        for (int i = 0; i < 5; i++) {
            int n = i;
            tx.executeWithoutResult(s -> trail.record(AuditEvent.of(actor, AuditAction.DEAD_LETTER_RESOLVED)
                    .merchant("m_audit_paging").detail("n", n)));
        }
        Map<?, ?> first = ops().getForObject("/api/admin/audit?merchantId=m_audit_paging&limit=2", Map.class);
        Map<?, ?> second = ops().getForObject("/api/admin/audit?merchantId=m_audit_paging&limit=2&cursor=" + first.get("nextCursor"), Map.class);
        Map<?, ?> third = ops().getForObject("/api/admin/audit?merchantId=m_audit_paging&limit=2&cursor=" + second.get("nextCursor"), Map.class);
        assertThat(List.of(first, second, third)).flatExtracting(p -> ((List<Map<String, Map<String, Object>>>) p.get("items")).stream()
                .map(e -> e.get("details").get("n")).toList()).containsExactly(4, 3, 2, 1, 0);
        assertThat(third.get("nextCursor")).isNull();

        assertThat(ops().getForEntity("/api/admin/audit?cursor=nonsense", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(ops().getForEntity("/api/admin/audit?limit=500", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(ops().getForEntity("/api/admin/audit?action=DELETED_EVERYTHING", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void onlyOpsMayReadTheTrail() {
        assertThat(http.getForEntity("/api/admin/audit", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(shop().getForEntity("/api/admin/audit", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // The merchant view is for merchants: ops have /api/admin/audit, and nobody gets in without a key.
        assertThat(ops().getForEntity("/api/audit", String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.getForEntity("/api/audit", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.withBasicAuth("prometheus", "metrics-change-me").getForEntity("/api/admin/audit", String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void anEventIsRecordedOnlyWithItsActionsTransaction() {
        Actor actor = new Actor(Actor.Type.OPS, "rollback-check");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            trail.record(AuditEvent.of(actor, AuditAction.LATE_SUCCESS_ACCEPTED).merchant("m_audit_tx"));
            throw new IllegalStateException("the action failed after recording");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(audit("merchantId=m_audit_tx")).isEmpty();

        // Outside a transaction it refuses, so it can't be called where the action isn't covered.
        assertThatThrownBy(() -> trail.record(AuditEvent.of(actor, AuditAction.LATE_SUCCESS_ACCEPTED)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void theTableIsAppendOnly() {
        tx.executeWithoutResult(s -> trail.record(AuditEvent.of(new Actor(Actor.Type.OPS, "x"), AuditAction.DEAD_LETTER_RESOLVED)
                .merchant("m_audit_ro")));
        for (String sql : List.of("update audit_events set actor = 'someone else' where merchant_id = 'm_audit_ro'",
                "delete from audit_events where merchant_id = 'm_audit_ro'",
                "truncate audit_events")) {
            assertThatThrownBy(() -> jdbc.sql(sql).update()).hasMessageContaining("audit_events is append-only");
        }
        assertThat(audit("merchantId=m_audit_ro")).singleElement().satisfies(e -> assertThat(e.get("actor")).isEqualTo("x"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> audit(String query) {
        var page = ops().getForEntity("/api/admin/audit?" + query, Map.class);
        assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) page.getBody().get("items");
    }

    private UUID create(String amount) {
        var res = shop().postForEntity("/api/payments", Map.of("amount", new BigDecimal(amount), "currency", "EUR",
                "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
