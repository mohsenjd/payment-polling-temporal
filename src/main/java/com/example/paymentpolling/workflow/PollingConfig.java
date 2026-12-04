package com.example.paymentpolling.workflow;

/**
 * Polling schedule, passed into the workflow as input (not read from Spring config inside the
 * workflow) so that changing configuration never changes the behaviour of a running workflow on replay.
 *
 * @param firstPollDelayMs wait before the first poll after submission. 0 in per-payment mode; in bulk mode
 *                         the changes feed normally delivers the result first, so the own poll is only a fallback.
 * @param unknownReferenceLimit give up after this many polls in a row where the provider says it doesn't know the
 *                              reference. 0 (workflows started before this setting existed) means the default, 3.
 */
public record PollingConfig(long firstPollDelayMs, long initialIntervalMs, double backoffCoefficient, long maxIntervalMs,
                            long timeoutMs, int pollsBeforeContinueAsNew, int unknownReferenceLimit) {

    static final int DEFAULT_UNKNOWN_REFERENCE_LIMIT = 3;

    int effectiveUnknownReferenceLimit() {
        return unknownReferenceLimit > 0 ? unknownReferenceLimit : DEFAULT_UNKNOWN_REFERENCE_LIMIT;
    }
}
