package com.example.paymentpolling.notification;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Which secrets sign a merchant's webhooks, newest first; every one listed signs. In order:
 * <ol>
 *   <li>the merchant's own active secrets, created through {@code POST /api/webhook/secrets} (encrypted in the
 *       database);</li>
 *   <li>otherwise {@code demo.merchant.webhook-secrets.<merchantId>} from the configuration (the older way);</li>
 *   <li>otherwise the app-wide {@code demo.merchant.webhook-secret}.</li>
 * </ol>
 */
@Component
@EnableConfigurationProperties(WebhookSecrets.Properties.class)
public class WebhookSecrets {

    /**
     * @param secretEncryptionKey   32 bytes, base64: the single key (id {@value SecretCipher#DEFAULT_KEY_ID}) that
     *                              encrypts the secrets merchants create, and decrypts those written as {@code v1:}
     * @param secretEncryptionKeys  key id → key: more keys, for rotation
     * @param secretEncryptionKeyId which key encrypts new secrets; needed when there is more than one
     */
    @ConfigurationProperties("demo.merchant")
    public record Properties(String webhookSecret, Map<String, List<String>> webhookSecrets, String secretEncryptionKey,
                             Map<String, String> secretEncryptionKeys, String secretEncryptionKeyId) {

        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Properties {
        }

        public Properties(String webhookSecret, Map<String, List<String>> webhookSecrets) {
            this(webhookSecret, webhookSecrets, null, null, null);
        }

        /** The key ring these settings describe; throws (and the app doesn't start) if they don't make one. */
        public SecretCipher cipher() {
            var keys = new java.util.LinkedHashMap<String, String>();
            if (secretEncryptionKeys != null) {
                keys.putAll(secretEncryptionKeys);
            }
            if (secretEncryptionKey != null && !secretEncryptionKey.isBlank()) {
                String other = keys.putIfAbsent(SecretCipher.DEFAULT_KEY_ID, secretEncryptionKey);
                if (other != null && !other.equals(secretEncryptionKey)) {
                    throw new IllegalArgumentException("demo.merchant.secret-encryption-key and secret-encryption-keys."
                            + SecretCipher.DEFAULT_KEY_ID + " are both set, to different keys: keep one");
                }
            }
            String current = secretEncryptionKeyId;
            if (current == null || current.isBlank()) {
                if (keys.size() > 1) {
                    throw new IllegalArgumentException("demo.merchant.secret-encryption-key-id must say which of "
                            + keys.keySet() + " encrypts new webhook secrets");
                }
                current = keys.isEmpty() ? SecretCipher.DEFAULT_KEY_ID : keys.keySet().iterator().next();
            }
            if (keys.isEmpty()) {
                throw new IllegalArgumentException("demo.merchant.secret-encryption-key must be set");
            }
            return new SecretCipher(keys, current);
        }

        boolean usesDemoKey() {
            String demo = "ZGVtby1vbmx5LWtleS1uZXZlci1pbi1wcm9kLTAxMjM=";
            return demo.equals(secretEncryptionKey)
                    || (secretEncryptionKeys != null && secretEncryptionKeys.containsValue(demo));
        }
    }

    private static final Logger log = LoggerFactory.getLogger(WebhookSecrets.class);

    private final Properties props;
    private final MerchantWebhookStore store;
    private final SecretCipher cipher;
    private final io.micrometer.core.instrument.Counter decryptFailures;

    @Autowired
    public WebhookSecrets(Properties props, MerchantWebhookStore store, io.micrometer.core.instrument.MeterRegistry registry) {
        if (props.webhookSecret() == null || props.webhookSecret().isBlank()) {
            throw new IllegalStateException("demo.merchant.webhook-secret must be set");
        }
        this.props = props;
        this.store = store;
        this.cipher = store == null ? null : props.cipher();
        this.decryptFailures = registry == null ? null : io.micrometer.core.instrument.Counter
                .builder("webhook.secret.decrypt.failures")
                .description("Merchant webhook secrets that could not be decrypted when signing (missing or wrong key)")
                .register(registry);
        if (props.webhookSecret().contains("change-me")) {
            log.warn("The default webhook secret is the demo value: set demo.merchant.webhook-secret before exposing this app");
        }
        if (store != null && props.usesDemoKey()) {
            log.warn("The webhook secret encryption key is the demo value: set demo.merchant.secret-encryption-key from a secret");
        }
    }

    /** Configuration only, no database (unit tests). */
    public WebhookSecrets(Properties props) {
        this(props, null, null);
    }

    /** Newest first; never empty. */
    public List<String> forMerchant(String merchantId) {
        if (store != null) {
            List<String> own;
            try {
                own = store.active(merchantId).stream().map(s -> cipher.decrypt(merchantId, s.ciphertext())).toList();
            } catch (RuntimeException e) {
                // Never fall back to another secret: the merchant would reject those webhooks. Fail (and retry).
                if (decryptFailures != null) {
                    decryptFailures.increment();
                }
                log.error("Can't sign webhooks for {}: {}", merchantId, e.getMessage());
                throw new CannotSignException(merchantId, e);
            }
            if (!own.isEmpty()) {
                return own;
            }
        }
        List<String> configured = props.webhookSecrets() == null ? null : props.webhookSecrets().get(merchantId);
        return configured == null || configured.isEmpty() ? List.of(props.webhookSecret()) : configured;
    }

    /** Where its secrets come from: DATABASE (its own), CONFIGURATION or DEFAULT (the app-wide one). */
    public String source(String merchantId) {
        if (store != null && !store.active(merchantId).isEmpty()) {
            return "DATABASE";
        }
        List<String> configured = props.webhookSecrets() == null ? null : props.webhookSecrets().get(merchantId);
        return configured == null || configured.isEmpty() ? "DEFAULT" : "CONFIGURATION";
    }

    /** The secret a merchant verifies with: its newest one. */
    public String currentFor(String merchantId) {
        return forMerchant(merchantId).get(0);
    }

    /** A merchant's own secret can't be decrypted (missing or wrong key). Ours to fix; the merchant sees no details. */
    public static final class CannotSignException extends IllegalStateException {
        CannotSignException(String merchantId, RuntimeException cause) {
            super("Can't sign webhooks for " + merchantId + ": " + cause.getMessage(), cause);
        }
    }

    /** The key ring; null without a database (unit tests). */
    SecretCipher cipher() {
        return cipher;
    }

    /** For a new secret: encrypted for this merchant. */
    String encrypt(String merchantId, String secret) {
        return cipher.encrypt(merchantId, secret);
    }
}
