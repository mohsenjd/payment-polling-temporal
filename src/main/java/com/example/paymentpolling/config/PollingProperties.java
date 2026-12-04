package com.example.paymentpolling.config;

import com.example.paymentpolling.workflow.PollingConfig;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param mode {@code per-payment}: every payment workflow polls the provider itself.
 *             {@code bulk}: one {@code psp-sync} workflow reads the provider's "changed since" feed and
 *             signals payment workflows; their own polling becomes a slow fallback ({@link Bulk#fallback}).
 */
@ConfigurationProperties("demo.polling")
public record PollingProperties(Mode mode, Duration initialInterval, double backoffCoefficient, Duration maxInterval,
                                Duration timeout, int pollsBeforeContinueAsNew, int unknownReferenceLimit,
                                double pspMaxRequestsPerSecond, Bulk bulk) {

    public enum Mode { PER_PAYMENT, BULK }

    public record Bulk(Duration syncInterval, Duration overlap, int pageSize, Duration initialLookback,
                       int passesBeforeContinueAsNew, Fallback fallback) {
    }

    /** Per-payment polling schedule used as a safety net in bulk mode. */
    public record Fallback(Duration firstPollDelay, Duration initialInterval, Duration maxInterval) {
    }

    public boolean bulkMode() {
        return mode == Mode.BULK;
    }

    public PollingConfig toConfig() {
        if (bulkMode()) {
            Fallback f = bulk.fallback();
            return new PollingConfig(f.firstPollDelay().toMillis(), f.initialInterval().toMillis(), backoffCoefficient,
                    f.maxInterval().toMillis(), timeout.toMillis(), pollsBeforeContinueAsNew, unknownReferenceLimit);
        }
        return new PollingConfig(0, initialInterval.toMillis(), backoffCoefficient, maxInterval.toMillis(),
                timeout.toMillis(), pollsBeforeContinueAsNew, unknownReferenceLimit);
    }
}
