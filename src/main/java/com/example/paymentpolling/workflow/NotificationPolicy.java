package com.example.paymentpolling.workflow;

/** How long a notification keeps retrying before it becomes a dead letter. Workflow input, like {@link PollingConfig}. */
public record NotificationPolicy(long retryWindowMs, long maxIntervalMs) {
}
