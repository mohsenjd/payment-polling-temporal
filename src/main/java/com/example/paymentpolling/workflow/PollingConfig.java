package com.example.paymentpolling.workflow;

/**
 * Polling schedule, passed into the workflow as input (not read from Spring config inside the
 * workflow) so that changing configuration never changes the behaviour of a running workflow on replay.
 *
 * @param firstPollDelayMs wait before the first poll after submission. 0 in per-payment mode; in bulk mode
 *                         the changes feed normally delivers the result first, so the own poll is only a fallback.
 */
public record PollingConfig(long firstPollDelayMs, long initialIntervalMs, double backoffCoefficient, long maxIntervalMs,
                            long timeoutMs, int pollsBeforeContinueAsNew) {
}
