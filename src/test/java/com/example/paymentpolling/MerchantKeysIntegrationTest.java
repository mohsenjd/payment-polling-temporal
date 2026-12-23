package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Rotating a merchant's API key without downtime, and the per-merchant rate limit. */
@Import(TestcontainersConfiguration.class)
@AutoConfigureMetrics
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.temporal.test-server.enabled=true",
        "demo.psp.fake-error-rate=0",
        "demo.rate-limit.merchants.m_rl.requests-per-second=1", // same settings as SecurityIntegrationTest:
        "demo.rate-limit.merchants.m_rl.burst=3",               // both share one app
        "demo.auth-failure-limit.trusted-proxies=127.0.0.1,::1", // tests pose as clients via X-Forwarded-For
})
class MerchantKeysIntegrationTest {

    @Autowired TestRestTemplate http;

    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }

    private TestRestTemplate withKey(String key) {
        return new TestRestTemplate(TestMerchants.builder().rootUri(http.getRootUri())
                .defaultHeader("Authorization", "Bearer " + key));
    }

    private HttpStatus listPayments(String key) {
        return HttpStatus.valueOf(withKey(key).getForEntity("/api/payments", String.class).getStatusCode().value());
    }

    private static final String KEYS = "/api/admin/merchants/m_keys/keys";

    @Test
    void rotateAKeyWithoutDowntime() {
        String oldKey = "test-key-m_keys";
        Map<String, Object> original = keys(KEYS).getFirst();
        assertThat(original).containsEntry("name", "Test key").containsEntry("active", true);
        assertThat(original).doesNotContainKeys("key", "keyHash");

        // 1. Ops create a second key. It is shown once, and not cached.
        ResponseEntity<Map> created = ops().postForEntity(KEYS, Map.of("name", "Rotation December"), Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getCacheControl()).isEqualTo("no-store");
        String newKey = (String) created.getBody().get("key");
        Map<?, ?> info = (Map<?, ?>) created.getBody().get("keyInfo");
        assertThat(newKey).startsWith("pk_").hasSize(46);
        assertThat(info.get("prefix")).isEqualTo(newKey.substring(0, 11));
        assertThat(info.get("createdBy")).isEqualTo("ops");

        // 2. Both keys work while the merchant switches.
        assertThat(listPayments(oldKey)).isEqualTo(HttpStatus.OK);
        assertThat(listPayments(newKey)).isEqualTo(HttpStatus.OK);

        // 3. The old key is revoked with an hour's grace: it keeps working until then.
        Map<?, ?> graced = ops().postForObject(KEYS + "/" + original.get("id") + "/revoke",
                Map.of("graceMinutes", 60, "reason", "routine rotation"), Map.class);
        assertThat(graced.get("active")).isEqualTo(true);
        assertThat(Instant.parse((String) graced.get("revokedAt")))
                .isBetween(Instant.now().plus(Duration.ofMinutes(59)), Instant.now().plus(Duration.ofMinutes(61)));
        assertThat(listPayments(oldKey)).isEqualTo(HttpStatus.OK);
        assertThat(ops().postForEntity(KEYS + "/" + original.get("id") + "/revoke", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT); // already revoked

        // 4. A key revoked now stops working on the next request: keys are not cached.
        String third = (String) ops().postForObject(KEYS, Map.of("name", "Short-lived"), Map.class).get("key");
        assertThat(listPayments(third)).isEqualTo(HttpStatus.OK);
        String thirdId = keyIdByName("Short-lived");
        Map<?, ?> revoked = ops().postForObject(KEYS + "/" + thirdId + "/revoke", Map.of(), Map.class);
        assertThat(revoked.get("active")).isEqualTo(false);
        assertThat(revoked.get("revokedBy")).isEqualTo("ops");
        ResponseEntity<Map> refused = withKey(third).getForEntity("/api/payments", Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refused.getBody().get("detail")).isEqualTo("Unknown or revoked API key");

        // 5. The new key is now the only one not on its way out: revoking it would lock the merchant out.
        String newId = keyIdByName("Rotation December");
        ResponseEntity<Map> last = ops().postForEntity(KEYS + "/" + newId + "/revoke", Map.of(), Map.class);
        assertThat(last.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) last.getBody().get("detail")).contains("last working key");
        assertThat(listPayments(newKey)).isEqualTo(HttpStatus.OK);

        // The list shows when each key was last used, to tell whether the merchant still uses the old one.
        Map<String, Object> newKeyRow = keys(KEYS).stream().filter(k -> k.get("id").equals(newId)).findFirst().orElseThrow();
        assertThat(newKeyRow.get("lastUsedAt")).isNotNull();

        // In an emergency (key leaked, merchant suspended), force does it.
        assertThat(ops().postForEntity(KEYS + "/" + newId + "/revoke?force=true", Map.of("reason", "leaked"), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(listPayments(newKey)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void keyAdministrationIsOpsOnlyAndValidated() {
        String keys2 = "/api/admin/merchants/m_keys2/keys";
        assertThat(http.getForEntity(keys2, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(withKey("test-key-m_keys2").getForEntity(keys2, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.withBasicAuth("prometheus", "metrics-change-me").postForEntity(keys2, Map.of("name", "x"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(ops().getForEntity("/api/admin/merchants/m_nobody/keys", String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ops().postForEntity(keys2 + "/00000000-0000-0000-0000-000000000000/revoke", null, String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ops().postForEntity(keys2, Map.of("name", " "), String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(ops().postForEntity(keys2 + "/" + keys(keys2).getFirst().get("id") + "/revoke", Map.of("graceMinutes", 20000),
                String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // over 7 days

        // At most 5 active keys: the seeded one plus 4.
        for (int i = 1; i <= 4; i++) {
            assertThat(ops().postForEntity(keys2, Map.of("name", "key " + i), String.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        ResponseEntity<Map> sixth = ops().postForEntity(keys2, Map.of("name", "one too many"), Map.class);
        assertThat(sixth.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) sixth.getBody().get("detail")).contains("already has 5 active keys");
    }

    @Test
    void aMerchantOverItsRateLimitGets429WithRetryAfter() {
        // m_rl: bursts of 3, then 1 request per second (set above).
        for (int i = 0; i < 3; i++) {
            assertThat(listPayments("test-key-m_rl")).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<Map> limited = withKey("test-key-m_rl").getForEntity("/api/payments", Map.class);
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat((String) limited.getBody().get("detail"))
                .isEqualTo("Rate limit for merchant m_rl exceeded (1 requests per second, bursts up to 3). Retry after 1 s.");

        // Other merchants and ops (support) are not affected.
        assertThat(listPayments("test-key-m_keys2")).isEqualTo(HttpStatus.OK);
        assertThat(ops().getForEntity("/api/payments?merchantId=m_rl", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Retry-After is honest: after it, the next request goes through.
        org.awaitility.Awaitility.await().pollDelay(Duration.ofMillis(1000)).atMost(Duration.ofSeconds(3))
                .until(() -> listPayments("test-key-m_rl") == HttpStatus.OK);

        String metrics = http.withBasicAuth("prometheus", "metrics-change-me").getForObject("/actuator/prometheus", String.class);
        assertThat(metrics).containsPattern("api_rate_limited_total\\{[^}]*merchant=\"m_rl\"[^}]*} [1-9]");
        assertThat(metrics).containsPattern("api_rate_limited_total\\{[^}]*merchant=\"m_it\"[^}]*} 0.0"); // there from startup
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> keys(String path) {
        return ops().getForObject(path, List.class);
    }

    private String keyIdByName(String name) {
        return (String) keys(KEYS).stream().filter(k -> name.equals(k.get("name"))).findFirst().orElseThrow().get("id");
    }
}
