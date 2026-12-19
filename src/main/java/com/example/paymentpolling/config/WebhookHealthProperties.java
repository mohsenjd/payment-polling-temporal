package com.example.paymentpolling.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * When a merchant whose webhook endpoint keeps failing is warned, and paused. All measured from the first failure
 * since the endpoint last accepted a webhook; any success starts over.
 *
 * @param warnAfter          first warning email
 * @param secondWarningAfter second warning email
 * @param pauseAfter         automatic webhooks are held instead of sent, with an email saying so
 * @param minFailures        failed attempts needed before any of these (one failure followed by silence isn't "keeps failing")
 * @param checkInterval      how often endpoints are checked, and held webhooks of resumed endpoints sent
 * @param catchUpBatch       held webhooks sent per merchant per check, oldest first
 */
@ConfigurationProperties("demo.webhook-health")
public record WebhookHealthProperties(Duration warnAfter, Duration secondWarningAfter, Duration pauseAfter,
                                      int minFailures, Duration checkInterval, int catchUpBatch) {

    private static final String P = "demo.webhook-health.";

    public WebhookHealthProperties {
        ConfigRules.positive(P + "warn-after", warnAfter);
        ConfigRules.positive(P + "check-interval", checkInterval);
        ConfigRules.required(P + "second-warning-after", secondWarningAfter);
        ConfigRules.longerThan(P + "second-warning-after", secondWarningAfter, P + "warn-after", warnAfter,
                "the warnings come in order");
        ConfigRules.required(P + "pause-after", pauseAfter);
        ConfigRules.longerThan(P + "pause-after", pauseAfter, P + "second-warning-after", secondWarningAfter,
                "a merchant is warned twice before its endpoint is paused");
        ConfigRules.between(P + "min-failures", minFailures, 1, 1000);
        ConfigRules.between(P + "catch-up-batch", catchUpBatch, 1, 1000);
    }
}
