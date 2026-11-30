package com.example.paymentpolling.workflow;

/**
 * Input of {@link PspSyncWorkflow}; also its state across continue-as-new.
 *
 * @param watermarkEpochMs newest provider "updatedAt" fully processed so far
 * @param overlapMs        each pass re-reads this far behind the watermark, to catch changes the provider
 *                         committed late or with a skewed clock. Re-delivered changes are harmless:
 *                         signals are idempotent and completed workflows ignore them.
 */
public record SyncInput(long watermarkEpochMs, long intervalMs, long overlapMs, int pageSize,
                        int passesBeforeContinueAsNew, SyncStatus totals) {

    SyncInput continueWith(long watermarkEpochMs, SyncStatus totals) {
        return new SyncInput(watermarkEpochMs, intervalMs, overlapMs, pageSize, passesBeforeContinueAsNew, totals);
    }
}
