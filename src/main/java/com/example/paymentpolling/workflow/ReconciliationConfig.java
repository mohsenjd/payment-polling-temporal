package com.example.paymentpolling.workflow;

/**
 * How long and how often a reconciliation keeps asking the provider. Workflow input, like {@link PollingConfig},
 * so changing config doesn't affect replay of running workflows.
 */
public record ReconciliationConfig(long initialIntervalMs, double backoffCoefficient, long maxIntervalMs, long windowMs) {
}
