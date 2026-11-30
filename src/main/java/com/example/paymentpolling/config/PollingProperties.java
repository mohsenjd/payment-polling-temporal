package com.example.paymentpolling.config;

import com.example.paymentpolling.workflow.PollingConfig;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("demo.polling")
public record PollingProperties(Duration initialInterval, double backoffCoefficient, Duration maxInterval,
                                Duration timeout, int pollsBeforeContinueAsNew, double pspMaxRequestsPerSecond) {

    public PollingConfig toConfig() {
        return new PollingConfig(initialInterval.toMillis(), backoffCoefficient, maxInterval.toMillis(),
                timeout.toMillis(), pollsBeforeContinueAsNew);
    }
}
