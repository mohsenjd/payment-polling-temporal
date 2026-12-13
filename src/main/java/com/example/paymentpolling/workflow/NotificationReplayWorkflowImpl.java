package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import io.temporal.activity.ActivityOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.spring.boot.WorkflowImpl;
import io.temporal.workflow.Workflow;
import java.time.Duration;

@WorkflowImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class NotificationReplayWorkflowImpl implements NotificationReplayWorkflow {

    private final DeadLetterActivities deadLetters = Workflow.newActivityStub(DeadLetterActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .setStartToCloseTimeout(Duration.ofSeconds(10))
                    .build());

    @Override
    public void replay(ReplayInput in) {
        NotificationActivities notifications = Notifications.stub(in.policy());
        try {
            if (in.chargebackId() != null) {
                if (in.channel() == NotificationChannel.CUSTOMER_EMAIL) {
                    notifications.sendChargebackEmail(in.chargebackId());
                } else {
                    notifications.notifyMerchantOfChargeback(in.chargebackId());
                }
            } else if (in.refundId() != null) {
                if (in.channel() == NotificationChannel.CUSTOMER_EMAIL) {
                    notifications.sendRefundEmail(in.refundId());
                } else {
                    notifications.notifyMerchantOfRefund(in.refundId());
                }
            } else if (in.channel() == NotificationChannel.CUSTOMER_EMAIL) {
                notifications.sendCustomerEmail(in.paymentId());
            } else {
                notifications.notifyMerchant(in.paymentId()); // same event id as before: merchant de-duplicates
            }
            deadLetters.markReplayed(in.deadLetterId());
        } catch (ActivityFailure e) {
            deadLetters.markReplayFailed(in.deadLetterId(), Notifications.describe(e));
        }
    }
}
