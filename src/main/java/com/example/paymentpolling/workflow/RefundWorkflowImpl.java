package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.psp.PspRefundResponse;
import com.example.paymentpolling.refund.RefundStatus;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.spring.boot.WorkflowImpl;
import io.temporal.workflow.Async;
import io.temporal.workflow.Promise;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;

@WorkflowImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class RefundWorkflowImpl implements RefundWorkflow {

    private static final Logger log = Workflow.getLogger(RefundWorkflowImpl.class);

    /** One status check = up to ~1 minute of quick retries for transient provider errors, like payment polling. */
    private final PspActivities psp = Workflow.newActivityStub(PspActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PSP_POLLING)
                    .setStartToCloseTimeout(Duration.ofSeconds(15))
                    .setScheduleToCloseTimeout(Duration.ofMinutes(1))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(1))
                            .setBackoffCoefficient(2.0)
                            .setMaximumInterval(Duration.ofSeconds(10))
                            .setDoNotRetry(PspActivitiesImpl.UNKNOWN_PAYMENT)
                            .build())
                    .build());

    /** Sending the refund: retried until the provider answers (no deadline), except a refusal. */
    private final PspActivities submitter = Workflow.newActivityStub(PspActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PSP_POLLING)
                    .setStartToCloseTimeout(Duration.ofSeconds(15))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(1))
                            .setBackoffCoefficient(2.0)
                            .setMaximumInterval(Duration.ofMinutes(1))
                            .setDoNotRetry(PspActivitiesImpl.REJECTED)
                            .build())
                    .build());

    private final RefundActivities refunds = Workflow.newActivityStub(RefundActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .setStartToCloseTimeout(Duration.ofSeconds(10))
                    .build());

    private final DeadLetterActivities deadLetters = Workflow.newActivityStub(DeadLetterActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .setStartToCloseTimeout(Duration.ofSeconds(10))
                    .build());

    private String phase = "STARTING";
    private int polls;
    private int pollErrors;
    private String lastPspStatus;
    private long nextPollAtMs;

    @Override
    public void refund(RefundInput in) {
        PollingConfig cfg = in.config();
        polls = in.pollsSoFar();
        String reference = in.pspRefundReference();
        if (reference == null) {
            phase = "SUBMITTING";
            PspRefundResponse created;
            try {
                created = submitter.createRefund(in.paymentPspReference(), in.refundId(), in.amount(), in.currency());
            } catch (ActivityFailure e) {
                if (e.getCause() instanceof ApplicationFailure af && PspActivitiesImpl.REJECTED.equals(af.getType())) {
                    complete(in, RefundStatus.FAILED, "Rejected by provider: " + af.getOriginalMessage());
                    return;
                }
                throw e; // not a provider answer (e.g. a bug): fail the workflow, visibly, rather than guess
            }
            reference = created.reference();
            refunds.recordRefundPspReference(in.refundId(), reference);
            lastPspStatus = created.status().name();
            if (created.status().isFinal()) {
                complete(in, created);
                return;
            }
        }

        phase = "POLLING";
        long interval = cfg.initialIntervalMs();
        int pollsThisRun = 0;
        while (true) {
            nextPollAtMs = Workflow.currentTimeMillis() + interval;
            Workflow.sleep(Duration.ofMillis(interval)); // durable timer: survives restarts
            PspRefundResponse res = poll(reference);
            pollsThisRun++;
            if (res != null && res.status().isFinal()) {
                complete(in, res);
                return;
            }
            if (pollsThisRun >= cfg.pollsBeforeContinueAsNew()) {
                Workflow.continueAsNew(in.continueWith(reference, polls)); // bounded history for slow refunds
            }
            interval = Math.min((long) (interval * cfg.backoffCoefficient()), cfg.maxIntervalMs());
        }
    }

    /** Null if the provider couldn't be reached or doesn't know the reference (yet): asked again later. */
    private PspRefundResponse poll(String reference) {
        try {
            PspRefundResponse res = psp.fetchRefund(reference);
            polls++;
            lastPspStatus = res.status().name();
            return res;
        } catch (ActivityFailure e) {
            pollErrors++;
            lastPspStatus = e.getCause() instanceof ApplicationFailure af && PspActivitiesImpl.UNKNOWN_PAYMENT.equals(af.getType())
                    ? "UNKNOWN_REFERENCE" : "POLL_ERROR";
            log.warn("Checking refund {} failed, will try again on schedule: {}", reference, e.getCause().getMessage());
            return null;
        }
    }

    private void complete(RefundInput in, PspRefundResponse res) {
        switch (res.status()) {
            case SUCCEEDED -> complete(in, RefundStatus.SUCCEEDED, null);
            default -> complete(in, RefundStatus.FAILED, res.failureReason());
        }
    }

    private void complete(RefundInput in, RefundStatus status, String reason) {
        phase = "FINALIZING";
        nextPollAtMs = 0;
        if (!refunds.finalizeRefund(in.refundId(), status, reason)) {
            phase = "DONE";
            return;
        }
        phase = "NOTIFYING";
        NotificationActivities notifications = Notifications.stub(in.notifications());
        Promise<Void> email = Async.procedure(notifications::sendRefundEmail, in.refundId());
        Promise<Void> merchant = Async.procedure(notifications::notifyMerchantOfRefund, in.refundId());
        awaitOrDeadLetter(email, NotificationChannel.CUSTOMER_EMAIL, in);
        awaitOrDeadLetter(merchant, NotificationChannel.MERCHANT_WEBHOOK, in);
        phase = "DONE";
    }

    private void awaitOrDeadLetter(Promise<Void> p, NotificationChannel channel, RefundInput in) {
        try {
            p.get();
        } catch (ActivityFailure e) {
            log.error("Giving up on {} for refund {}; dead-lettering it", channel, in.refundId());
            deadLetters.recordRefundDeadLetter(in.paymentId(), in.refundId(), channel, Notifications.describe(e));
        }
    }

    @Override
    public TrackingProgress progress() {
        return new TrackingProgress(phase, polls, pollErrors, 0, lastPspStatus,
                nextPollAtMs == 0 ? null : Instant.ofEpochMilli(nextPollAtMs).toString());
    }
}
