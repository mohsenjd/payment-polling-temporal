package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.spring.boot.WorkflowImpl;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;

@WorkflowImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class PspSyncWorkflowImpl implements PspSyncWorkflow {

    private static final Logger log = Workflow.getLogger(PspSyncWorkflowImpl.class);

    /** A page retries transient provider errors for up to a minute; after that the pass is skipped and retried next interval. */
    private final PspSyncActivities sync = Workflow.newActivityStub(PspSyncActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PSP_POLLING)
                    .setStartToCloseTimeout(Duration.ofSeconds(30))
                    .setScheduleToCloseTimeout(Duration.ofMinutes(1))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(1))
                            .setBackoffCoefficient(2.0)
                            .setMaximumInterval(Duration.ofSeconds(15))
                            .build())
                    .build());

    private long watermark;
    private SyncStatus totals;

    @Override
    public void run(SyncInput in) {
        watermark = in.watermarkEpochMs();
        totals = in.totals() != null ? in.totals() : SyncStatus.empty();

        for (int pass = 0; pass < in.passesBeforeContinueAsNew(); pass++) {
            syncPass(in);
            Workflow.sleep(Duration.ofMillis(in.intervalMs()));
        }
        // Bounded history: start a fresh run that carries the watermark and totals.
        Workflow.continueAsNew(in.continueWith(watermark, totals));
    }

    /** Reads every page changed since (watermark - overlap). Only a fully read pass moves the watermark. */
    private void syncPass(SyncInput in) {
        long since = watermark - in.overlapMs();
        long newWatermark = watermark;
        String cursor = null;
        long pages = 0, changes = 0, signalled = 0;
        try {
            do {
                SyncPageResult page = sync.syncPage(since, cursor, in.pageSize());
                pages++;
                changes += page.changes();
                signalled += page.signalled();
                newWatermark = Math.max(newWatermark, page.maxUpdatedAtEpochMs());
                cursor = page.nextCursor();
            } while (cursor != null);
            watermark = newWatermark;
            record(1, pages, changes, signalled, 0);
        } catch (ActivityFailure e) {
            // Watermark unchanged, so the next pass re-reads everything this one missed.
            log.warn("Sync pass failed, will retry next interval: {}", e.getCause().getMessage());
            record(1, pages, changes, signalled, 1);
        }
    }

    private void record(long passes, long pages, long changes, long signalled, long failed) {
        totals = new SyncStatus(Instant.ofEpochMilli(watermark).toString(), totals.passes() + passes,
                totals.pages() + pages, totals.changesSeen() + changes, totals.signalled() + signalled,
                totals.failedPasses() + failed, Instant.ofEpochMilli(Workflow.currentTimeMillis()).toString());
    }

    @Override
    public SyncStatus status() {
        return totals;
    }
}
