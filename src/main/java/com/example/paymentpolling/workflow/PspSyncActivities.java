package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface PspSyncActivities {
    /** Reads one page of changes since {@code sinceEpochMs} (after {@code cursor}) and signals final ones. */
    SyncPageResult syncPage(long sinceEpochMs, String cursor, int limit);
}
