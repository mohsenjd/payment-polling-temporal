package com.example.paymentpolling.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param retention              how long delivery attempts are kept (and shown)
 * @param cleanupInterval        how often older ones are deleted
 * @param onDemandSendsPerMinute test webhooks and redeliveries a merchant may ask for, per minute on average
 * @param onDemandBurst          and at once
 */
@ConfigurationProperties("demo.webhook-deliveries")
public record WebhookDeliveryProperties(Duration retention, Duration cleanupInterval, int onDemandSendsPerMinute,
                                        int onDemandBurst) {

    private static final String P = "demo.webhook-deliveries.";

    public WebhookDeliveryProperties {
        ConfigRules.positive(P + "retention", retention);
        ConfigRules.positive(P + "cleanup-interval", cleanupInterval);
        ConfigRules.between(P + "on-demand-sends-per-minute", onDemandSendsPerMinute, 1, 600);
        ConfigRules.between(P + "on-demand-burst", onDemandBurst, 1, 100);
    }
}
