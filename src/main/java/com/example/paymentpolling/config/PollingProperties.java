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

    private static final String P = "demo.polling.";

    public PollingProperties {
        ConfigRules.required(P + "mode", mode);
        ConfigRules.positive(P + "initial-interval", initialInterval);
        ConfigRules.positive(P + "max-interval", maxInterval);
        ConfigRules.notBelow(P + "max-interval", maxInterval, P + "initial-interval", initialInterval,
                "the backoff can only grow");
        ConfigRules.atLeast(P + "backoff-coefficient", backoffCoefficient, 1.0, "below 1 the checks would get ever closer");
        ConfigRules.positive(P + "timeout", timeout);
        ConfigRules.longerThan(P + "timeout", timeout, P + "initial-interval", initialInterval,
                "every payment would expire before its first status check");
        ConfigRules.atLeast(P + "polls-before-continue-as-new", pollsBeforeContinueAsNew, 1);
        ConfigRules.atLeast(P + "unknown-reference-limit", unknownReferenceLimit, 1);
        ConfigRules.positive(P + "psp-max-requests-per-second", pspMaxRequestsPerSecond);
        ConfigRules.required(P + "bulk", bulk);
    }

    public record Bulk(Duration syncInterval, Duration overlap, int pageSize, Duration initialLookback,
                       int passesBeforeContinueAsNew, Fallback fallback) {

        private static final String B = P + "bulk.";

        public Bulk {
            ConfigRules.positive(B + "sync-interval", syncInterval);
            ConfigRules.notNegative(B + "overlap", overlap);
            ConfigRules.between(B + "page-size", pageSize, 1, 1000);
            ConfigRules.notNegative(B + "initial-lookback", initialLookback);
            ConfigRules.atLeast(B + "passes-before-continue-as-new", passesBeforeContinueAsNew, 1);
            ConfigRules.required(B + "fallback", fallback);
        }
    }

    /** Per-payment polling schedule used as a safety net in bulk mode. */
    public record Fallback(Duration firstPollDelay, Duration initialInterval, Duration maxInterval) {

        private static final String F = P + "bulk.fallback.";

        public Fallback {
            ConfigRules.notNegative(F + "first-poll-delay", firstPollDelay);
            ConfigRules.positive(F + "initial-interval", initialInterval);
            ConfigRules.positive(F + "max-interval", maxInterval);
            ConfigRules.notBelow(F + "max-interval", maxInterval, F + "initial-interval", initialInterval,
                    "the backoff can only grow");
        }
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
