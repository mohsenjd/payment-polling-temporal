package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/** Re-sends one dead-lettered notification, with the same durable retries as the original attempt. */
@WorkflowInterface
public interface NotificationReplayWorkflow {

    /**
     * @param refundId     set if the notification was about a refund; null (also in older inputs) otherwise
     * @param chargebackId set if it was about a chargeback; null (also in older inputs) otherwise
     */
    record ReplayInput(String deadLetterId, String paymentId, NotificationChannel channel, NotificationPolicy policy,
                       String refundId, String chargebackId) {

        public ReplayInput(String deadLetterId, String paymentId, NotificationChannel channel, NotificationPolicy policy) {
            this(deadLetterId, paymentId, channel, policy, null, null);
        }

        public ReplayInput(String deadLetterId, String paymentId, NotificationChannel channel, NotificationPolicy policy,
                           String refundId) {
            this(deadLetterId, paymentId, channel, policy, refundId, null);
        }
    }

    static String workflowId(String deadLetterId) {
        return "dead-letter-replay-" + deadLetterId;
    }

    @WorkflowMethod
    void replay(ReplayInput input);
}
