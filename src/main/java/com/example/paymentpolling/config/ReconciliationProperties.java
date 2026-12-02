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

    public ReconciliationConfig toConfig() {
        return new ReconciliationConfig(initialInterval.toMillis(), backoffCoefficient, maxInterval.toMillis(),
                window.toMillis());
    }
}
