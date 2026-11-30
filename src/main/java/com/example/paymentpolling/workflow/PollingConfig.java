package com.example.paymentpolling.workflow;

/**
 * Polling schedule, passed into the workflow as input (not read from Spring config inside the
 * workflow) so that changing configuration never changes the behaviour of a running workflow on replay.
 */
public record PollingConfig(long initialIntervalMs, double backoffCoefficient, long maxIntervalMs,
                            long timeoutMs, int pollsBeforeContinueAsNew) {
}
