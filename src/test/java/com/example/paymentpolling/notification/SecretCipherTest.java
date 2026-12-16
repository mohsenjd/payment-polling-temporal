package com.example.paymentpolling.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class SecretCipherTest {

    private static final String KEY = "ZGVtby1vbmx5LWtleS1uZXZlci1pbi1wcm9kLTAxMjM=";

    @Test
    void roundTripsAndNeverRepeatsACiphertext() {
        var cipher = new SecretCipher(KEY);
        String a = cipher.encrypt("m_1", "whsec_abc");
        String b = cipher.encrypt("m_1", "whsec_abc");
        assertThat(a).startsWith("v1:").doesNotContain("whsec_abc").isNotEqualTo(b); // fresh nonce each time
        assertThat(cipher.decrypt("m_1", a)).isEqualTo("whsec_abc");
    }

    @Test
    void aCiphertextOnlyOpensForItsMerchantAndKey() {
        String stored = new SecretCipher(KEY).encrypt("m_1", "whsec_abc");
        assertThatThrownBy(() -> new SecretCipher(KEY).decrypt("m_2", stored)).hasMessageContaining("could not be decrypted");
        String otherKey = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        assertThatThrownBy(() -> new SecretCipher(otherKey).decrypt("m_1", stored)).hasMessageContaining("could not be decrypted");
    }

    @Test
    void theKeyMustBe32Bytes() {
        assertThatThrownBy(() -> new SecretCipher("c2hvcnQ=")).hasMessageContaining("must be 32 bytes");
        assertThatThrownBy(() -> new SecretCipher("not base64!")).hasMessageContaining("must be base64");
        assertThatThrownBy(() -> new SecretCipher(null)).hasMessageContaining("must be 32 bytes");
    }
}
