package com.example.paymentpolling.config;

import com.example.paymentpolling.workflow.ReconciliationConfig;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param sweepInterval how often {@code ExpiredPaymentReconciler} looks for expired payments to reconcile
 * @param window        how long to keep asking the provider before handing the payment to a person
 */
@ConfigurationProperties("demo.reconciliation")
public record ReconciliationProperties(Duration sweepInterval, Duration initialInterval, double backoffCoefficient,
                                       Duration maxInterval, Duration window) {

    private static final String P = "demo.reconciliation.";

    public ReconciliationProperties {
        ConfigRules.positive(P + "sweep-interval", sweepInterval);
        ConfigRules.positive(P + "initial-interval", initialInterval);
        ConfigRules.positive(P + "max-interval", maxInterval);
        ConfigRules.notBelow(P + "max-interval", maxInterval, P + "initial-interval", initialInterval,
                "the backoff can only grow");
        ConfigRules.atLeast(P + "backoff-coefficient", backoffCoefficient, 1.0, "below 1 the checks would get ever closer");
        ConfigRules.positive(P + "window", window);
        ConfigRules.longerThan(P + "window", window, P + "initial-interval", initialInterval,
                "it would hand every payment to a person without asking the provider once");
    }

    public ReconciliationConfig toConfig() {
        return new ReconciliationConfig(initialInterval.toMillis(), backoffCoefficient, maxInterval.toMillis(),
                window.toMillis());
    }
}
