package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import io.temporal.activity.ActivityOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.spring.boot.WorkflowImpl;
import io.temporal.workflow.Async;
import io.temporal.workflow.Promise;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import org.slf4j.Logger;

@WorkflowImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class ChargebackWorkflowImpl implements ChargebackWorkflow {

    private static final Logger log = Workflow.getLogger(ChargebackWorkflowImpl.class);

    private final ActivityOptions db = ActivityOptions.newBuilder()
            .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
            .setStartToCloseTimeout(Duration.ofSeconds(10))
            .build();
    private final DeadLetterActivities deadLetters = Workflow.newActivityStub(DeadLetterActivities.class, db);
    private final ChargebackActivities chargebacks = Workflow.newActivityStub(ChargebackActivities.class, db);

    @Override
    public void notifyChargeback(Input in) {
        NotificationActivities notifications = Notifications.stub(in.notifications());
        Promise<Void> email = Async.procedure(notifications::sendChargebackEmail, in.chargebackId());
        Promise<Void> merchant = Async.procedure(notifications::notifyMerchantOfChargeback, in.chargebackId());
        awaitOrDeadLetter(email, NotificationChannel.CUSTOMER_EMAIL, in);
        awaitOrDeadLetter(merchant, NotificationChannel.MERCHANT_WEBHOOK, in);
        chargebacks.markNotified(in.chargebackId());
    }

    private void awaitOrDeadLetter(Promise<Void> p, NotificationChannel channel, Input in) {
        try {
            p.get();
        } catch (ActivityFailure e) {
            log.error("Giving up on {} for chargeback {}; dead-lettering it", channel, in.chargebackId());
            deadLetters.recordChargebackDeadLetter(in.paymentId(), in.chargebackId(), channel, Notifications.describe(e));
        }
    }
}
