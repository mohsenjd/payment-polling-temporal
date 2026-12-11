package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/** Re-sends one dead-lettered notification, with the same durable retries as the original attempt. */
@WorkflowInterface
public interface NotificationReplayWorkflow {

    /** @param refundId set if the notification was about a refund; null (also in older inputs) for the payment's own */
    record ReplayInput(String deadLetterId, String paymentId, NotificationChannel channel, NotificationPolicy policy,
                       String refundId) {

        public ReplayInput(String deadLetterId, String paymentId, NotificationChannel channel, NotificationPolicy policy) {
            this(deadLetterId, paymentId, channel, policy, null);
        }
    }

    static String workflowId(String deadLetterId) {
        return "dead-letter-replay-" + deadLetterId;
    }

    @WorkflowMethod
    void replay(ReplayInput input);
}
