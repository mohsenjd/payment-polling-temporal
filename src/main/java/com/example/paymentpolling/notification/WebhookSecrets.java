package com.example.paymentpolling.notification;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Which secrets sign a merchant's webhooks. {@code webhook-secrets.<merchantId>} lists that merchant's active
 * secrets, newest first; merchants without an entry use {@code webhook-secret}.
 *
 * <p>Rotating a merchant's secret: add the new one in front (both sign), let the merchant switch to verifying with
 * the new one, then remove the old one.
 */
@Component
@EnableConfigurationProperties(WebhookSecrets.Properties.class)
public class WebhookSecrets {

    @ConfigurationProperties("demo.merchant")
    public record Properties(String webhookSecret, Map<String, List<String>> webhookSecrets) {
    }

    private static final Logger log = LoggerFactory.getLogger(WebhookSecrets.class);

    private final Properties props;

    public WebhookSecrets(Properties props) {
        if (props.webhookSecret() == null || props.webhookSecret().isBlank()) {
            throw new IllegalStateException("demo.merchant.webhook-secret must be set");
        }
        this.props = props;
        if (props.webhookSecret().contains("change-me")) {
            log.warn("The default webhook secret is the demo value: set demo.merchant.webhook-secret before exposing this app");
        }
    }

    /** Newest first; never empty. */
    public List<String> forMerchant(String merchantId) {
        List<String> own = props.webhookSecrets() == null ? null : props.webhookSecrets().get(merchantId);
        return own == null || own.isEmpty() ? List.of(props.webhookSecret()) : own;
    }

    /** The secret a merchant verifies with: its newest one. */
    public String currentFor(String merchantId) {
        return forMerchant(merchantId).get(0);
    }
}
