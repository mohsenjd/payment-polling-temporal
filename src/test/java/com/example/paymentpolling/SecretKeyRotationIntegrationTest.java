package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.paymentpolling.notification.WebhookSecrets;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Rotating the key that encrypts webhook secrets: the app runs with the old key (id "default", from
 * demo.merchant.secret-encryption-key) and a new current one ("k2"); secrets written under the old key keep signing,
 * re-encryption moves them to the new one, and a secret under a key that isn't configured fails loudly.
 */
@Import(TestcontainersConfiguration.class)
@org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=18090",
        "spring.temporal.test-server.enabled=true",
        "demo.merchant.fake-failure-rate=0",
        "demo.settlement.daily-run=false",
        "demo.merchant.secret-encryption-keys.k2=" + SecretKeyRotationIntegrationTest.NEW_KEY,
        "demo.merchant.secret-encryption-key-id=k2",
})
class SecretKeyRotationIntegrationTest {

    static final String NEW_KEY = "YW5vdGhlci0zMi1ieXRlLWtleS1mb3Itcm90YXRpb24="; // "another-32-byte-key-for-rotation"
    private static final String OLD_KEY = "ZGVtby1vbmx5LWtleS1uZXZlci1pbi1wcm9kLTAxMjM=";

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient jdbc;
    @Autowired WebhookSecrets secrets;

    private TestRestTemplate ops() {
        return http.withBasicAuth("ops", "ops-change-me");
    }

    @Test
    @SuppressWarnings("unchecked")
    void secretsMoveToTheNewKeyAndKeepSigningThroughout() throws Exception {
        // As they were before key ids: one under the old key; and one under a key this app was never given.
        UUID old = insert("m_rot", legacyV1(OLD_KEY, "m_rot", "whsec_from_before"));
        UUID lost = insert("m_rot_other", "v2:gone:" + Base64.getEncoder().encodeToString(new byte[40]));

        Map<String, Object> before = ops().getForObject("/api/admin/webhook-secrets/keys", Map.class);
        assertThat(before).containsEntry("currentKeyId", "k2");
        assertThat((List<Map<String, Object>>) before.get("keys")).extracting(k -> k.get("keyId") + " " + k.get("current")
                + " " + k.get("configured") + " " + k.get("active")).containsExactly("default false true 1", "k2 true true 0", "gone false false 1");
        assertThat((List<?>) before.get("removable")).isEmpty();
        assertThat(metrics()).containsPattern("webhook_secrets_unreadable\\{[^}]*} 1(\\.0)?\\n");

        // The old key still decrypts: m_rot's webhooks sign and verify; new secrets go under k2.
        assertThat(secrets.forMerchant("m_rot")).containsExactly("whsec_from_before");
        assertThat(test("m_rot")).containsEntry("delivered", true);

        // A secret under a missing key: no webhook goes out signed with anything else; counted.
        Map<String, Object> failing = test("m_rot_other");
        assertThat(failing).containsEntry("delivered", false);
        assertThat(failing.get("error")).isEqualTo(com.example.paymentpolling.notification.DeliveryErrors.CANT_SIGN); // no key ids for merchants
        assertThat(metrics()).containsPattern("webhook_secret_decrypt_failures_total\\{[^}]*} [1-9]");

        // Re-encrypt: the old one moves to k2 (same secret), the unreadable one is reported and left alone.
        Map<String, Object> done = ops().postForObject("/api/admin/webhook-secrets/re-encrypt", null, Map.class);
        assertThat(done).containsEntry("reEncrypted", 1).containsEntry("failed", 1);
        assertThat((List<String>) done.get("failedIds")).containsExactly(lost.toString());
        assertThat(ciphertext(old)).startsWith("v2:k2:");
        assertThat(ciphertext(lost)).startsWith("v2:gone:");
        assertThat(secrets.forMerchant("m_rot")).containsExactly("whsec_from_before");
        assertThat(test("m_rot")).containsEntry("delivered", true);
        assertThat((List<String>) ((Map<String, Object>) done.get("status")).get("removable")).containsExactly("default");

        // A secret created now is under k2 already; running again changes nothing.
        String created = (String) TestMerchants.as(http, "m_rot").postForObject("/api/webhook/secrets", null, Map.class).get("id");
        assertThat(ciphertext(UUID.fromString(created))).startsWith("v2:k2:");
        Map<String, Object> again = ops().postForObject("/api/admin/webhook-secrets/re-encrypt", null, Map.class);
        assertThat(again).containsEntry("reEncrypted", 0).containsEntry("failed", 1);

        // Audited; ops only.
        assertThat(jdbc.sql("select count(*) from audit_events where action = 'WEBHOOK_SECRETS_REENCRYPTED'").query(Integer.class).single())
                .isEqualTo(2);
        assertThat(TestMerchants.as(http, "m_rot").postForEntity("/api/admin/webhook-secrets/re-encrypt", null, String.class)
                .getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(http.getForEntity("/api/admin/webhook-secrets/keys", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> test(String merchant) {
        return TestMerchants.as(http, merchant).postForObject("/api/webhook/test", null, Map.class);
    }

    private String metrics() {
        return http.withBasicAuth("prometheus", "metrics-change-me").getForObject("/actuator/prometheus", String.class);
    }

    private UUID insert(String merchant, String ciphertext) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into merchant_webhook_secrets (id, merchant_id, ciphertext) values (?, ?, ?)")
                .params(id, merchant, ciphertext).update();
        return id;
    }

    private String ciphertext(UUID id) {
        return jdbc.sql("select ciphertext from merchant_webhook_secrets where id = ?").param(id).query(String.class).single();
    }

    /** What SecretCipher wrote before key ids: v1:base64(nonce|ct|tag), associated data the merchant id. */
    private static String legacyV1(String base64Key, String merchantId, String secret) throws Exception {
        byte[] nonce = new byte[12];
        new java.security.SecureRandom().nextBytes(nonce);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Base64.getDecoder().decode(base64Key), "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(merchantId.getBytes(StandardCharsets.UTF_8));
        byte[] ct = c.doFinal(secret.getBytes(StandardCharsets.UTF_8));
        byte[] out = Arrays.copyOf(nonce, 12 + ct.length);
        System.arraycopy(ct, 0, out, 12, ct.length);
        return "v1:" + Base64.getEncoder().encodeToString(out);
    }
}
