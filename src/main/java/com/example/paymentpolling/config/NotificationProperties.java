package com.example.paymentpolling.config;

import com.example.paymentpolling.workflow.NotificationPolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param retryWindow how long a customer email or merchant webhook keeps retrying before it becomes a dead letter
 * @param maxInterval cap on the backoff between attempts
 */
@ConfigurationProperties("demo.notifications")
public record NotificationProperties(Duration retryWindow, Duration maxInterval) {

    public NotificationPolicy toPolicy() {
        return new NotificationPolicy(retryWindow.toMillis(), maxInterval.toMillis());
    }
}
