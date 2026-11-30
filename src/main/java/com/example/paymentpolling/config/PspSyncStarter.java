package com.example.paymentpolling.config;

import com.example.paymentpolling.workflow.PspSyncWorkflow;
import com.example.paymentpolling.workflow.SyncInput;
import com.example.paymentpolling.workflow.SyncStatus;
import com.example.paymentpolling.workflow.TaskQueues;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * In bulk mode, makes sure the single {@code psp-sync} workflow is running. Every app instance tries;
 * the fixed workflow ID means exactly one runs, and it survives restarts of any instance.
 *
 * <p>In per-payment mode it stops a {@code psp-sync} left over from an earlier bulk-mode deployment,
 * which would otherwise keep reading the feed (it lives in Temporal, not in this JVM).
 */
@Component
public class PspSyncStarter implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PspSyncStarter.class);

    private final WorkflowClient client;
    private final PollingProperties polling;

    public PspSyncStarter(WorkflowClient client, PollingProperties polling) {
        this.client = client;
        this.polling = polling;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!polling.bulkMode()) {
            stopLeftover();
            return;
        }
        var bulk = polling.bulk();
        PspSyncWorkflow workflow = client.newWorkflowStub(PspSyncWorkflow.class, WorkflowOptions.newBuilder()
                .setWorkflowId(PspSyncWorkflow.WORKFLOW_ID)
                .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                .build());
        long watermark = Instant.now().minus(bulk.initialLookback()).toEpochMilli();
        try {
            WorkflowClient.start(workflow::run, new SyncInput(watermark, bulk.syncInterval().toMillis(),
                    bulk.overlap().toMillis(), bulk.pageSize(), bulk.passesBeforeContinueAsNew(), SyncStatus.empty()));
            log.info("Started {} workflow (bulk polling mode)", PspSyncWorkflow.WORKFLOW_ID);
        } catch (WorkflowExecutionAlreadyStarted e) {
            log.info("{} workflow already running", PspSyncWorkflow.WORKFLOW_ID);
        }
    }

    private void stopLeftover() {
        try {
            client.newUntypedWorkflowStub(PspSyncWorkflow.WORKFLOW_ID).terminate("polling mode is per-payment");
            log.info("Stopped leftover {} workflow (polling mode is per-payment)", PspSyncWorkflow.WORKFLOW_ID);
        } catch (WorkflowNotFoundException e) {
            // not running: nothing to do
        }
    }
}
