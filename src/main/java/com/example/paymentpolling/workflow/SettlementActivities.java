package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityInterface;

/** Database side of a settlement run. Every method is idempotent. */
@ActivityInterface
public interface SettlementActivities {

    /** Marks the day RUNNING under this run id. */
    void startRun(String date, String runId);

    /** Checks the day's stored lines against our records, records discrepancies, clears stale ones. */
    SettlementResult match(String date, String runId);

    /** Marks the day COMPLETED with its counts, if this is still its latest run. */
    void finishRun(String date, String runId, SettlementResult result);

    /** Starts the notification of every chargeback recorded but not yet notified (any day's). Returns how many. */
    int notifyChargebacks();
}
