package com.example.paymentpolling.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param retention              how long delivery attempts are kept (and shown)
 * @param cleanupInterval        how often older ones are deleted
 * @param redeliveriesPerMinute  redeliveries a merchant may ask for per minute
 */
@ConfigurationProperties("demo.webhook-deliveries")
public record WebhookDeliveryProperties(Duration retention, Duration cleanupInterval, int redeliveriesPerMinute) {

    private static final String P = "demo.webhook-deliveries.";

    public WebhookDeliveryProperties {
        ConfigRules.positive(P + "retention", retention);
        ConfigRules.positive(P + "cleanup-interval", cleanupInterval);
        ConfigRules.between(P + "redeliveries-per-minute", redeliveriesPerMinute, 1, 1000);
    }
}
