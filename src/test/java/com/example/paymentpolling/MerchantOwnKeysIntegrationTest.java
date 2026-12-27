package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A merchant rotates its own API key with the key itself: no ops involved, only its own keys visible. */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.temporal.test-server.enabled=true",
        "demo.settlement.daily-run=false",
})
class MerchantOwnKeysIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient jdbc;

    private TestRestTemplate withKey(String key) {
        return new TestRestTemplate(TestMerchants.builder().rootUri(http.getRootUri())
                .defaultHeader("Authorization", "Bearer " + key));
    }

    private HttpStatus status(String key) {
        return HttpStatus.valueOf(withKey(key).getForEntity("/api/payments", String.class).getStatusCode().value());
    }

    @Test
    void aMerchantRotatesItsOwnKey() {
        String oldKey = "test-key-m_ownkeys";
        TestRestTemplate me = TestMerchants.as(http, "m_ownkeys");

        // Nobody without a key, and ops (who have their own endpoints) are not merchants.
        assertThat(http.getForEntity("/api/keys", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.withBasicAuth("ops", "ops-change-me").getForEntity("/api/keys", String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // List: only its own, never the key itself.
        List<?> listed = me.getForObject("/api/keys", List.class);
        assertThat(listed).hasSize(1);
        assertThat(((Map<?, ?>) listed.getFirst()).containsKey("key")).isFalse();
        assertThat(((Map<?, ?>) listed.getFirst()).containsKey("keyHash")).isFalse();

        // 1. A new key, shown once and not cached; both work while the merchant switches.
        ResponseEntity<Map> created = me.postForEntity("/api/keys", Map.of("name", "Rotation"), Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getCacheControl()).isEqualTo("no-store");
        String newKey = (String) created.getBody().get("key");
        Map<?, ?> info = (Map<?, ?>) created.getBody().get("keyInfo");
        assertThat(info.get("createdBy")).isEqualTo("m_ownkeys");
        assertThat(status(oldKey)).isEqualTo(HttpStatus.OK);
        assertThat(status(newKey)).isEqualTo(HttpStatus.OK);

        // Another merchant sees none of this, and can't revoke these keys: a 404, as if they didn't exist.
        TestRestTemplate other = TestMerchants.as(http, "m_ownkeys_other");
        assertThat(other.getForObject("/api/keys", List.class)).hasSize(1);
        String oldId = (String) ((Map<?, ?>) listed.getFirst()).get("id");
        assertThat(other.postForEntity("/api/keys/" + oldId + "/revoke", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        // 2. It revokes the old key, with the old key itself (now): the new one carries on.
        ResponseEntity<Map> revoked = me.postForEntity("/api/keys/" + oldId + "/revoke", Map.of("reason", "rotated"), Map.class);
        assertThat(revoked.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(oldKey)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(newKey)).isEqualTo(HttpStatus.OK);

        // 3. The last working key can't be revoked, and there is no force.
        String newId = (String) info.get("id");
        TestRestTemplate withNew = withKey(newKey);
        ResponseEntity<String> last = withNew.postForEntity("/api/keys/" + newId + "/revoke?force=true", null, String.class);
        assertThat(last.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(newKey)).isEqualTo(HttpStatus.OK);

        // It was audited, with the merchant as the actor.
        assertThat(jdbc.sql("select count(*) from audit_events where merchant_id = 'm_ownkeys' and actor_type = 'MERCHANT'"
                + " and action in ('API_KEY_CREATED', 'API_KEY_REVOKED')").query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    void atMostFiveActiveKeys() {
        TestRestTemplate me = TestMerchants.as(http, "m_ownkeys_other");
        for (int i = 0; i < 4; i++) {
            assertThat(me.postForEntity("/api/keys", Map.of("name", "k" + i), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        assertThat(me.postForEntity("/api/keys", Map.of("name", "one too many"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(me.postForEntity("/api/keys", Map.of("name", ""), String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
