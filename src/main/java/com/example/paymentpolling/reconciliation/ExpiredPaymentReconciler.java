package com.example.paymentpolling.reconciliation;

import com.example.paymentpolling.config.NotificationProperties;
import com.example.paymentpolling.config.ReconciliationProperties;
import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.workflow.ReconciliationWorkflow;
import com.example.paymentpolling.workflow.TaskQueues;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Starts a {@link ReconciliationWorkflow} for every EXPIRED payment that has no reconciliation yet,
 * including ones that expired before this feature existed.
 *
 * <p>A sweep rather than a start from the tracking workflow: that needs no change to the (long-running)
 * tracking workflow code, and a failed start is simply retried on the next sweep. Every instance sweeps;
 * the workflow ID {@code reconcile-<paymentId>} lets only one start, and the workflow's first step records
 * the reconciliation, so later sweeps skip the payment.
 */
@Component
public class ExpiredPaymentReconciler {

    private static final Logger log = LoggerFactory.getLogger(ExpiredPaymentReconciler.class);

    private final PaymentRepository payments;
    private final WorkflowClient client;
    private final ReconciliationProperties props;
    private final NotificationProperties notifications;

    public ExpiredPaymentReconciler(PaymentRepository payments, WorkflowClient client, ReconciliationProperties props,
                                    NotificationProperties notifications) {
        this.payments = payments;
        this.client = client;
        this.props = props;
        this.notifications = notifications;
    }

    @Scheduled(initialDelayString = "${demo.reconciliation.sweep-interval}", fixedDelayString = "${demo.reconciliation.sweep-interval}")
    public void startMissing() {
        for (Payment p : payments.findExpiredWithoutReconciliation(PageRequest.of(0, 100))) {
            String paymentId = p.getId().toString();
            ReconciliationWorkflow wf = client.newWorkflowStub(ReconciliationWorkflow.class, WorkflowOptions.newBuilder()
                    .setWorkflowId(ReconciliationWorkflow.workflowId(paymentId))
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    // Never run twice for one payment, even after the first run has completed.
                    .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                    .build());
            try {
                WorkflowClient.start(wf::reconcile, new ReconciliationWorkflow.Input(paymentId, p.getPspReference(),
                        props.toConfig(), notifications.toPolicy()));
                log.info("Reconciling expired payment {}", paymentId);
            } catch (WorkflowExecutionAlreadyStarted e) {
                // started by another instance or an earlier sweep; its first step hasn't recorded it yet
            } catch (RuntimeException e) {
                log.warn("Cannot start reconciliation for {} now: {}", paymentId, e.getMessage());
                return; // Temporal is probably down; try again next sweep
            }
        }
    }
}
