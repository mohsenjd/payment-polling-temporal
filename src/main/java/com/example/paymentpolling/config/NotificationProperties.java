package com.example.paymentpolling.config;

import com.example.paymentpolling.workflow.NotificationPolicy;
import com.example.paymentpolling.workflow.CallTimeouts;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param retryWindow how long a customer email or merchant webhook keeps retrying before it becomes a dead letter
 * @param maxInterval cap on the backoff between attempts
 */
@ConfigurationProperties("demo.notifications")
public record NotificationProperties(Duration retryWindow, Duration maxInterval) {

    private static final String P = "demo.notifications.";

    public NotificationProperties {
        ConfigRules.positive(P + "retry-window", retryWindow);
        ConfigRules.positive(P + "max-interval", maxInterval);
        ConfigRules.notBelow(P + "max-interval", maxInterval, "the first retry's wait", CallTimeouts.NOTIFICATION_FIRST_RETRY,
                "Temporal refuses a retry policy whose cap is below its first interval, so no email or webhook would go out");
        ConfigRules.notBelow(P + "retry-window", retryWindow, "the first retry's wait", CallTimeouts.NOTIFICATION_FIRST_RETRY,
                "it would give up before retrying even once");
    }

    public NotificationPolicy toPolicy() {
        return new NotificationPolicy(retryWindow.toMillis(), maxInterval.toMillis());
    }
}
