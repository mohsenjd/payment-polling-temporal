package com.example.paymentpolling.workflow;

import java.util.UUID;

/**
 * Workflow input. The last three fields carry state across continue-as-new so a long-running
 * poll keeps its original deadline and backoff position.
 */
public record TrackPaymentInput(String paymentId, String pspReference, PollingConfig config,
                                long deadlineEpochMs, long nextIntervalMs, int pollsSoFar) {

    public static TrackPaymentInput start(UUID paymentId, String pspReference, PollingConfig config) {
        return new TrackPaymentInput(paymentId.toString(), pspReference, config, 0, 0, 0);
    }
}
