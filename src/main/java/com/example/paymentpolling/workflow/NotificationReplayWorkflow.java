package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/** Re-sends one dead-lettered notification, with the same durable retries as the original attempt. */
@WorkflowInterface
public interface NotificationReplayWorkflow {

    record ReplayInput(String deadLetterId, String paymentId, NotificationChannel channel, NotificationPolicy policy) {
    }

    static String workflowId(String deadLetterId) {
        return "dead-letter-replay-" + deadLetterId;
    }

    @WorkflowMethod
    void replay(ReplayInput input);
}
