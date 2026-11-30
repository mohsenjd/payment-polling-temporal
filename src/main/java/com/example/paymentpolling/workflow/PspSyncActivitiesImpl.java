package com.example.paymentpolling.workflow;

import com.example.paymentpolling.metrics.PaymentMetrics;
import com.example.paymentpolling.payment.PaymentService;
import com.example.paymentpolling.psp.PspChange;
import com.example.paymentpolling.psp.PspChangesPage;
import com.example.paymentpolling.psp.PspClient;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.spring.boot.ActivityImpl;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
@ActivityImpl(taskQueues = TaskQueues.PSP_POLLING) // shares the provider rate limit with per-payment polling
public class PspSyncActivitiesImpl implements PspSyncActivities {

    private static final Logger log = LoggerFactory.getLogger(PspSyncActivitiesImpl.class);

    private final PspClient psp;
    private final WorkflowClient workflowClient;
    private final PaymentMetrics metrics;

    public PspSyncActivitiesImpl(PspClient psp, WorkflowClient workflowClient, PaymentMetrics metrics) {
        this.psp = psp;
        this.workflowClient = workflowClient;
        this.metrics = metrics;
    }

    @Override
    public SyncPageResult syncPage(long sinceEpochMs, String cursor, int limit) {
        PspChangesPage page = psp.listChanges(Instant.ofEpochMilli(sinceEpochMs), cursor, limit);
        long maxUpdatedAt = 0;
        int signalled = 0;
        for (PspChange change : page.items()) {
            maxUpdatedAt = Math.max(maxUpdatedAt, change.updatedAt().toEpochMilli());
            if (change.status().isFinal() && signal(change)) {
                signalled++;
            }
        }
        metrics.syncPage(page.items().size(), signalled);
        if (!page.items().isEmpty()) {
            log.info("Changes feed: {} changes, {} payment workflows signalled", page.items().size(), signalled);
        }
        return new SyncPageResult(page.nextCursor(), maxUpdatedAt, page.items().size(), signalled);
    }

    /**
     * Signals are delivered at most once per signal call but may be repeated across passes (overlap,
     * activity retries); the payment workflow treats them idempotently.
     */
    private boolean signal(PspChange change) {
        String workflowId;
        try {
            workflowId = PaymentService.workflowId(UUID.fromString(change.clientReference()));
        } catch (IllegalArgumentException e) {
            return false; // not one of ours
        }
        try {
            workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class, workflowId).providerUpdate(change.toResponse());
            return true;
        } catch (WorkflowNotFoundException e) {
            return false; // already completed (e.g. its own fallback poll got there first) or unknown
        }
    }
}
