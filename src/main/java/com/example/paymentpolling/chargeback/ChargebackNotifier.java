package com.example.paymentpolling.chargeback;

import com.example.paymentpolling.config.NotificationProperties;
import com.example.paymentpolling.workflow.ChargebackWorkflow;
import com.example.paymentpolling.workflow.TaskQueues;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Starts the notification workflow of every recorded chargeback that has none yet. Called after each settlement run
 * (and safe to call any time): the workflow id comes from the chargeback, and its id may never be reused, so a
 * chargeback is notified once even if this runs twice.
 */
@Service
public class ChargebackNotifier {

    private static final Logger log = LoggerFactory.getLogger(ChargebackNotifier.class);

    private final ChargebackStore store;
    private final WorkflowClient workflowClient;
    private final NotificationProperties notifications;

    public ChargebackNotifier(ChargebackStore store, WorkflowClient workflowClient, NotificationProperties notifications) {
        this.store = store;
        this.workflowClient = workflowClient;
        this.notifications = notifications;
    }

    /** @return how many workflows this call started */
    public int startPending() {
        int started = 0;
        for (Chargeback c : store.toNotify(500)) {
            ChargebackWorkflow wf = workflowClient.newWorkflowStub(ChargebackWorkflow.class, WorkflowOptions.newBuilder()
                    .setWorkflowId(ChargebackWorkflow.workflowId(c.id().toString()))
                    .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .build());
            try {
                WorkflowClient.start(wf::notifyChargeback, new ChargebackWorkflow.Input(c.id().toString(),
                        c.paymentId().toString(), notifications.toPolicy()));
                started++;
                log.info("Chargeback {} of payment {}: notifying merchant {}", c.reference(), c.paymentId(), c.merchantId());
            } catch (WorkflowExecutionAlreadyStarted e) {
                // started before, and the mark below didn't happen: just mark it now
            }
            store.notifyStarted(c.id());
        }
        return started;
    }
}
