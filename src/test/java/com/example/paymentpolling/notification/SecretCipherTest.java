package com.example.paymentpolling.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class SecretCipherTest {

    private static final String KEY = "ZGVtby1vbmx5LWtleS1uZXZlci1pbi1wcm9kLTAxMjM=";
    private static final String NEW_KEY = Base64.getEncoder().encodeToString("another-32-byte-key-for-rotation".getBytes(StandardCharsets.UTF_8));

    @Test
    void roundTripsAndNeverRepeatsACiphertext() {
        var cipher = new SecretCipher(KEY);
        String a = cipher.encrypt("m_1", "whsec_abc");
        String b = cipher.encrypt("m_1", "whsec_abc");
        assertThat(a).startsWith("v2:default:").doesNotContain("whsec_abc").isNotEqualTo(b); // fresh nonce each time
        assertThat(cipher.decrypt("m_1", a)).isEqualTo("whsec_abc");
        assertThat(SecretCipher.keyIdOf(a)).isEqualTo("default");
        assertThat(cipher.needsReEncryption(a)).isFalse();
    }

    @Test
    void aCiphertextOnlyOpensForItsMerchantAndKey() {
        String stored = new SecretCipher(KEY).encrypt("m_1", "whsec_abc");
        assertThatThrownBy(() -> new SecretCipher(KEY).decrypt("m_2", stored)).hasMessageContaining("could not be decrypted");
        String otherKey = Base64.getEncoder().encodeToString(new byte[32]);
        assertThatThrownBy(() -> new SecretCipher(otherKey).decrypt("m_1", stored)).hasMessageContaining("could not be decrypted");
    }

    @Test
    void secretsWrittenBeforeKeyIdsStillDecrypt() throws Exception {
        String v1 = legacyV1(KEY, "m_1", "whsec_old");
        var ring = new SecretCipher(Map.of("default", KEY, "2026-12", NEW_KEY), "2026-12");
        assertThat(SecretCipher.keyIdOf(v1)).isEqualTo("default");
        assertThat(ring.decrypt("m_1", v1)).isEqualTo("whsec_old");
        assertThat(ring.needsReEncryption(v1)).isTrue();
        assertThatThrownBy(() -> ring.decrypt("m_2", v1)).hasMessageContaining("could not be decrypted");
    }

    @Test
    void aRingDecryptsWithAnyKeyAndEncryptsWithTheCurrentOne() {
        String old = new SecretCipher(KEY).encrypt("m_1", "whsec_abc");
        var ring = new SecretCipher(Map.of("default", KEY, "2026-12", NEW_KEY), "2026-12");
        assertThat(ring.decrypt("m_1", old)).isEqualTo("whsec_abc");
        assertThat(ring.needsReEncryption(old)).isTrue();
        String moved = ring.encrypt("m_1", ring.decrypt("m_1", old));
        assertThat(moved).startsWith("v2:2026-12:");
        assertThat(ring.needsReEncryption(moved)).isFalse();
        assertThat(ring.keyIds()).containsExactlyInAnyOrder("default", "2026-12");

        // Once the old key is removed, what it encrypted can't be read: hence re-encrypt first.
        var newOnly = new SecretCipher(Map.of("2026-12", NEW_KEY), "2026-12");
        assertThat(newOnly.decrypt("m_1", moved)).isEqualTo("whsec_abc");
        assertThatThrownBy(() -> newOnly.decrypt("m_1", old)).hasMessageContaining("key 'default', which is not configured");
    }

    @Test
    void theKeyIdIsBoundToTheCiphertext() {
        var ring = new SecretCipher(Map.of("a", KEY, "b", KEY), "a"); // same key bytes, two ids
        String stored = ring.encrypt("m_1", "whsec_abc");
        assertThatThrownBy(() -> ring.decrypt("m_1", stored.replace("v2:a:", "v2:b:"))).hasMessageContaining("could not be decrypted");
    }

    @Test
    void keysAndTheCurrentIdAreChecked() {
        assertThatThrownBy(() -> new SecretCipher("c2hvcnQ=")).hasMessageContaining("must be 32 bytes");
        assertThatThrownBy(() -> new SecretCipher("not base64!")).hasMessageContaining("must be base64");
        assertThatThrownBy(() -> new SecretCipher(null)).hasMessageContaining("must be 32 bytes");
        assertThatThrownBy(() -> new SecretCipher(Map.of("2026-12", "c2hvcnQ="), "2026-12"))
                .hasMessageContaining("secret-encryption-keys.2026-12 must be 32 bytes");
        assertThatThrownBy(() -> new SecretCipher(Map.of("2026-12", NEW_KEY), "2027-01"))
                .hasMessageContaining("'2027-01', which is not one of the configured keys");
        assertThatThrownBy(() -> new SecretCipher(Map.of("has:colon", NEW_KEY), "has:colon")).hasMessageContaining("must be 1-32 letters");
    }

    @Test
    void settingsMakeARing() {
        assertThat(props(KEY, null, null).cipher().currentKeyId()).isEqualTo("default");
        assertThat(props(null, Map.of("2026-12", NEW_KEY), null).cipher().currentKeyId()).isEqualTo("2026-12");
        var both = props(KEY, Map.of("2026-12", NEW_KEY), "2026-12").cipher();
        assertThat(both.keyIds()).containsExactlyInAnyOrder("default", "2026-12");
        assertThat(both.currentKeyId()).isEqualTo("2026-12");
        assertThatThrownBy(() -> props(KEY, Map.of("2026-12", NEW_KEY), null).cipher())
                .hasMessageContaining("secret-encryption-key-id must say which of");
        assertThatThrownBy(() -> props(KEY, Map.of("default", NEW_KEY), null).cipher()).hasMessageContaining("both set");
        assertThatThrownBy(() -> props(null, null, null).cipher()).hasMessageContaining("must be set");
    }

    private static WebhookSecrets.Properties props(String key, Map<String, String> keys, String id) {
        return new WebhookSecrets.Properties("secret", null, key, keys, id);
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
