package com.example.paymentpolling.workflow;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * A single long-running workflow (ID {@value #WORKFLOW_ID}) that reads the provider's "changed since"
 * feed on a timer and signals the affected payment workflows. One call every few seconds replaces
 * one call per pending payment.
 */
@WorkflowInterface
public interface PspSyncWorkflow {

    String WORKFLOW_ID = "psp-sync";

    @WorkflowMethod
    void run(SyncInput input);

    @QueryMethod
    SyncStatus status();
}
