package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.merchant.FakeMerchantController;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.notification.WebhookSecrets;
import java.math.BigDecimal;
import java.time.Duration;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Merchants manage their webhook URL and signing secrets over real HTTP; the fake merchant verifies what we send. */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18088",
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.psp.fake-success-rate=1.0",
        "demo.psp.fake-settle-min=0s",
        "demo.psp.fake-settle-max=0s",
        "demo.merchant.fake-failure-rate=0",
        "demo.polling.initial-interval=200ms",
        "demo.settlement.daily-run=false",
})
class MerchantWebhookIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired WebhookSecrets secrets;
    @Autowired FakeMerchantController merchant;
    @Autowired JdbcClient jdbc;

    private TestRestTemplate hook() {
        return TestMerchants.as(http, "m_hook");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aMerchantRotatesItsOwnSecretAndWebhooksAreSignedWithIt() {
        Map<String, Object> before = hook().getForObject("/api/webhook", Map.class);
        assertThat(before).containsEntry("url", null).containsEntry("secretsSource", "DEFAULT")
                .containsEntry("effectiveUrl", "http://localhost:18088/fake-merchant/webhook");
        assertThat((List<?>) before.get("secrets")).isEmpty();

        // A test event before anything changes: signed with the app-wide secret, accepted by the fake merchant.
        Map<String, Object> test = hook().postForObject("/api/webhook/test", null, Map.class);
        assertThat(test).containsEntry("delivered", true);
        assertThat(merchant.list()).filteredOn(e -> test.get("eventId").equals(e.eventId())).singleElement()
                .satisfies(e -> assertThat(e.type()).isEqualTo("webhook.test"));

        // Its own secret: shown once, stored encrypted, signs from now on.
        ResponseEntity<Map> created = hook().postForEntity("/api/webhook/secrets", null, Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getCacheControl()).isEqualTo("no-store");
        String first = (String) created.getBody().get("secret");
        String firstId = (String) created.getBody().get("id");
        assertThat(first).startsWith("whsec_").hasSizeGreaterThan(40);
        assertThat(secrets.forMerchant("m_hook")).containsExactly(first);
        assertThat(jdbc.sql("select ciphertext from merchant_webhook_secrets where id = ?::uuid").param(firstId)
                .query(String.class).single()).startsWith("v2:default:").doesNotContain(first);
        Map<String, Object> after = hook().getForObject("/api/webhook", Map.class);
        assertThat(after).containsEntry("secretsSource", "DATABASE");
        assertThat(after.toString()).doesNotContain(first);
        assertThat(secrets.forMerchant("m_hook_other")).doesNotContain(first); // only this merchant's

        // A real payment's webhook verifies with the new secret (the fake merchant checks against the newest).
        UUID payment = pay();
        await().atMost(Duration.ofSeconds(30)).until(() -> merchant.list().stream()
                .anyMatch(e -> (payment + ":SUCCEEDED").equals(e.eventId())));
        assertThat(jdbc.sql("select merchant_callback_url from payments where id = ?").param(payment)
                .query(String.class).optional()).isEmpty(); // no URL of its own: the merchant's, at send time

        // Rotation: both sign, then the old one is retired; the last one can't be.
        String second = (String) hook().postForObject("/api/webhook/secrets", null, Map.class).get("secret");
        assertThat(secrets.forMerchant("m_hook")).containsExactly(second, first);
        assertThat(hook().exchange("/api/webhook/secrets/" + firstId, HttpMethod.DELETE, null, Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(secrets.forMerchant("m_hook")).containsExactly(second);
        String secondId = (String) ((List<Map<String, Object>>) hook().getForObject("/api/webhook", Map.class).get("secrets"))
                .get(0).get("id");
        assertThat(hook().exchange("/api/webhook/secrets/" + secondId, HttpMethod.DELETE, null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(hook().exchange("/api/webhook/secrets/" + firstId, HttpMethod.DELETE, null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND); // already retired
        assertThat(TestMerchants.as(http, "m_hook_other").exchange("/api/webhook/secrets/" + secondId, HttpMethod.DELETE,
                null, Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND); // not yours
        hook().postForEntity("/api/webhook/secrets", null, Map.class);
        hook().postForEntity("/api/webhook/secrets", null, Map.class);
        assertThat(hook().postForEntity("/api/webhook/secrets", null, Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // 3 max

        // In the merchant's own audit trail, never with a secret.
        List<Map<String, Object>> audit = (List<Map<String, Object>>) hook().getForObject("/api/audit?limit=100", Map.class).get("items");
        assertThat(audit).extracting(e -> e.get("action")).contains("WEBHOOK_SECRET_CREATED", "WEBHOOK_SECRET_RETIRED");
        assertThat(audit.toString()).doesNotContain(first, second);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theUrlIsCheckedTestedAndCanGoBackToTheDefault() {
        assertThat(put("http://169.254.169.254/latest/meta-data/").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put("ftp://example.com/hook").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // A public address nothing answers on (TEST-NET-3): accepted, and the test delivery says it didn't arrive.
        ResponseEntity<Map> set = put("https://203.0.113.10/webhooks");
        assertThat(set.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(set.getBody()).containsEntry("url", "https://203.0.113.10/webhooks")
                .containsEntry("effectiveUrl", "https://203.0.113.10/webhooks");
        Map<String, Object> test = TestMerchants.as(http, "m_hook_other").postForObject("/api/webhook/test", null, Map.class);
        assertThat(test).containsEntry("delivered", false).containsEntry("url", "https://203.0.113.10/webhooks");
        assertThat((String) test.get("error")).isNotBlank();

        ResponseEntity<Map> reset = TestMerchants.as(http, "m_hook_other").exchange("/api/webhook", HttpMethod.PUT,
                new HttpEntity<>(Map.of()), Map.class);
        assertThat(reset.getBody()).containsEntry("url", null).containsEntry("effectiveUrl", "http://localhost:18088/fake-merchant/webhook");

        List<Map<String, Object>> audit = (List<Map<String, Object>>) TestMerchants.as(http, "m_hook_other")
                .getForObject("/api/audit?action=WEBHOOK_URL_CHANGED", Map.class).get("items");
        assertThat(audit).extracting(e -> ((Map<String, Object>) e.get("details")).get("url"))
                .containsExactly("(app default)", "https://203.0.113.10/webhooks"); // newest first
    }

    @Test
    void onlyTheMerchantItself() {
        assertThat(http.getForEntity("/api/webhook", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.withBasicAuth("ops", "ops-change-me").getForEntity("/api/webhook", String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.postForEntity("/api/webhook/secrets", null, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private ResponseEntity<Map> put(String url) {
        return TestMerchants.as(http, "m_hook_other").exchange("/api/webhook", HttpMethod.PUT, new HttpEntity<>(Map.of("url", url)), Map.class);
    }

    @SuppressWarnings("unchecked")
    private UUID pay() {
        var res = hook().postForEntity("/api/payments", Map.of("amount", new BigDecimal("21.00"), "currency", "EUR",
                "customerEmail", "buyer@example.com"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) res.getBody().get("id"));
    }
}
