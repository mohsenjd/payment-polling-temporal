package com.example.paymentpolling.workflow;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Workflow input. {@code pspReference} is null on the first run: the workflow itself submits the
 * payment to the provider, so a payment can never exist at the provider without a tracker.
 * The last three fields carry state across continue-as-new so a long-running poll keeps its
 * original deadline and backoff position.
 */
public record TrackPaymentInput(String paymentId, BigDecimal amount, String currency, String pspReference,
                                PollingConfig config, NotificationPolicy notifications,
                                long deadlineEpochMs, long nextIntervalMs, int pollsSoFar) {

    public static TrackPaymentInput start(UUID paymentId, BigDecimal amount, String currency, PollingConfig config,
                                          NotificationPolicy notifications) {
        return new TrackPaymentInput(paymentId.toString(), amount, currency, null, config, notifications, 0, 0, 0);
    }

    TrackPaymentInput continueWith(String pspReference, long deadlineEpochMs, long nextIntervalMs, int pollsSoFar) {
        return new TrackPaymentInput(paymentId, amount, currency, pspReference, config, notifications, deadlineEpochMs,
                nextIntervalMs, pollsSoFar);
    }
}
