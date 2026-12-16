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

    /** @param secretEncryptionKey 32 bytes, base64: encrypts the secrets merchants create */
    @ConfigurationProperties("demo.merchant")
    public record Properties(String webhookSecret, Map<String, List<String>> webhookSecrets, String secretEncryptionKey) {

        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Properties {
        }

        public Properties(String webhookSecret, Map<String, List<String>> webhookSecrets) {
            this(webhookSecret, webhookSecrets, null);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(WebhookSecrets.class);

    private final Properties props;
    private final MerchantWebhookStore store;
    private final SecretCipher cipher;

    @Autowired
    public WebhookSecrets(Properties props, MerchantWebhookStore store) {
        if (props.webhookSecret() == null || props.webhookSecret().isBlank()) {
            throw new IllegalStateException("demo.merchant.webhook-secret must be set");
        }
        this.props = props;
        this.store = store;
        this.cipher = store == null ? null : new SecretCipher(props.secretEncryptionKey());
        if (props.webhookSecret().contains("change-me")) {
            log.warn("The default webhook secret is the demo value: set demo.merchant.webhook-secret before exposing this app");
        }
        if (store != null && "ZGVtby1vbmx5LWtleS1uZXZlci1pbi1wcm9kLTAxMjM=".equals(props.secretEncryptionKey())) {
            log.warn("The webhook secret encryption key is the demo value: set demo.merchant.secret-encryption-key from a secret");
        }
    }

    /** Configuration only, no database (unit tests). */
    public WebhookSecrets(Properties props) {
        this(props, null);
    }

    /** Newest first; never empty. */
    public List<String> forMerchant(String merchantId) {
        if (store != null) {
            List<String> own = store.active(merchantId).stream().map(s -> cipher.decrypt(merchantId, s.ciphertext())).toList();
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

    /** For a new secret: encrypted for this merchant. */
    String encrypt(String merchantId, String secret) {
        return cipher.encrypt(merchantId, secret);
    }
}
