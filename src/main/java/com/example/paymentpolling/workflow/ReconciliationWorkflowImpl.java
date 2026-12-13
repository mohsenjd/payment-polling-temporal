package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.psp.PspPaymentResponse;
import com.example.paymentpolling.psp.PspStatus;
import com.example.paymentpolling.reconciliation.ReconciliationStatus;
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
import java.util.HashSet;
import java.util.Set;
import org.slf4j.Logger;

@WorkflowImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class ReconciliationWorkflowImpl implements ReconciliationWorkflow {

    private static final Logger log = Workflow.getLogger(ReconciliationWorkflowImpl.class);

    /** Same budget per check as tracking: about a minute of quick retries, then wait for the next check. */
    private final PspActivities psp = Workflow.newActivityStub(PspActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PSP_POLLING) // shares the provider rate limit
                    .setStartToCloseTimeout(Duration.ofSeconds(15))
                    .setScheduleToCloseTimeout(Duration.ofMinutes(1))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(1))
                            .setBackoffCoefficient(2.0)
                            .setMaximumInterval(Duration.ofSeconds(10))
                            .setDoNotRetry(PspActivitiesImpl.UNKNOWN_PAYMENT)
                            .build())
                    .build());

    private final ReconciliationActivities db = Workflow.newActivityStub(ReconciliationActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .setStartToCloseTimeout(Duration.ofSeconds(10))
                    .build());

    private final DeadLetterActivities deadLetters = Workflow.newActivityStub(DeadLetterActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .setStartToCloseTimeout(Duration.ofSeconds(10))
                    .build());

    private String phase = ReconciliationStatus.CHECKING.name();
    private boolean acceptable;      // only a late success can be accepted
    private boolean acceptRequested;
    private String resolveNote;
    private String refundId;          // set by a refund decision, cleared again if that refund fails
    private String refundNote;
    private final Set<String> failedRefunds = new HashSet<>(); // a retried signal for one of these is ignored
    private boolean referenceUnknown; // the provider's last answer for our reference was "no such payment"

    @Override
    public void reconcile(Input in) {
        String paymentId = in.paymentId();
        ReconciliationConfig cfg = in.config();
        db.begin(paymentId, in.pspReference());

        long deadline = now() + cfg.windowMs();
        long interval = cfg.initialIntervalMs();
        String reference = in.pspReference();
        PspPaymentResponse last = null;
        while (true) {
            PspPaymentResponse res = reference == null ? lookup(paymentId) : poll(reference);
            if (res != null) {
                last = res;
                reference = res.reference();
            }
            if ((res != null && res.status().isFinal()) || now() >= deadline) {
                break;
            }
            Workflow.sleep(Duration.ofMillis(Math.min(interval, deadline - now())));
            interval = Math.min((long) (interval * cfg.backoffCoefficient()), cfg.maxIntervalMs());
        }

        ReconciliationStatus outcome;
        String providerStatus;
        String detail;
        if (last != null && last.status() == PspStatus.SUCCEEDED) {
            outcome = ReconciliationStatus.NEEDS_ACTION;
            providerStatus = last.status().name();
            detail = "Provider settled the payment after it expired: money moved. Accept it, or refund it.";
            acceptable = true;
        } else if (last != null && last.status().isFinal()) {
            outcome = ReconciliationStatus.CONFIRMED_UNPAID;
            providerStatus = last.status().name();
            detail = "Provider " + last.status().name().toLowerCase()
                    + (last.declineReason() == null ? "" : " (" + last.declineReason() + ")") + ": no money moved";
        } else if (reference == null) {
            outcome = ReconciliationStatus.NOT_AT_PROVIDER;
            providerStatus = "NOT_FOUND";
            detail = "Provider has no payment for this id: it was never submitted";
        } else {
            outcome = ReconciliationStatus.NEEDS_ACTION;
            if (last == null && referenceUnknown) {
                providerStatus = "UNKNOWN_REFERENCE";
                detail = "Provider does not recognise reference " + reference
                        + ": ask the provider what happened to it, then resolve";
            } else {
                providerStatus = last == null ? "UNKNOWN" : last.status().name();
                detail = "Still no final status at the provider after " + Duration.ofMillis(cfg.windowMs())
                        + ": check with the provider, then resolve";
            }
        }
        db.recordOutcome(paymentId, outcome, providerStatus, reference, detail);
        if (outcome != ReconciliationStatus.NEEDS_ACTION) {
            phase = outcome.name();
            return;
        }

        // Wait as long as it takes for a person: costs nothing while waiting, survives restarts.
        log.warn("Payment {} needs a reconciliation decision: {}", paymentId, detail);
        while (true) {
            phase = ReconciliationStatus.NEEDS_ACTION.name();
            Workflow.await(() -> acceptRequested || resolveNote != null || refundId != null);

            if (acceptRequested) {
                phase = "ACCEPTING";
                if (db.acceptLateSuccess(paymentId)) {
                    notifyCustomerAndMerchant(paymentId, in.notifications());
                }
                phase = ReconciliationStatus.ACCEPTED.name();
                return;
            }
            if (resolveNote != null) {
                db.resolve(paymentId, resolveNote);
                phase = ReconciliationStatus.RESOLVED.name();
                return;
            }

            phase = ReconciliationStatus.REFUNDING.name();
            db.startRefunding(paymentId, refundId);
            RefundCheck refund = awaitRefund(refundId, cfg);
            if (refund.status() == RefundStatus.SUCCEEDED) {
                db.finishRefunding(paymentId, "Refunded (refund " + refundId + ")" + (refundNote == null ? "" : ": " + refundNote));
                phase = ReconciliationStatus.REFUNDED.name();
                return;
            }
            db.refundFailed(paymentId, "Refund " + refundId + " failed"
                    + (refund.reason() == null ? "" : " (" + refund.reason() + ")")
                    + ": the money is still with the merchant. Refund again, accept it, or resolve with a note.");
            failedRefunds.add(refundId);
            refundId = null;
            refundNote = null;
        }
    }

    /**
     * The refund has its own workflow (provider call, polling, notifications); this only waits for its outcome in our
     * database, checking soon at first and then less often.
     */
    private RefundCheck awaitRefund(String refundId, ReconciliationConfig cfg) {
        long interval = Math.min(cfg.initialIntervalMs(), 5_000);
        while (true) {
            RefundCheck check = db.checkRefund(refundId);
            if (check.status().isFinal()) {
                return check;
            }
            Workflow.sleep(Duration.ofMillis(interval));
            interval = Math.min((long) (interval * cfg.backoffCoefficient()), cfg.maxIntervalMs());
        }
    }

    /** The payment is now SUCCEEDED, so these send "Your payment was successful" and payment.succeeded. */
    private void notifyCustomerAndMerchant(String paymentId, NotificationPolicy policy) {
        NotificationActivities notifications = Notifications.stub(policy);
        Promise<Void> email = Async.procedure(notifications::sendCustomerEmail, paymentId);
        Promise<Void> merchant = Async.procedure(notifications::notifyMerchant, paymentId);
        awaitOrDeadLetter(email, NotificationChannel.CUSTOMER_EMAIL, paymentId);
        awaitOrDeadLetter(merchant, NotificationChannel.MERCHANT_WEBHOOK, paymentId);
    }

    private void awaitOrDeadLetter(Promise<Void> p, NotificationChannel channel, String paymentId) {
        try {
            p.get();
        } catch (ActivityFailure e) {
            deadLetters.recordDeadLetter(paymentId, channel, Notifications.describe(e));
        }
    }

    /** null if the provider has no such payment, or could not be reached this time. */
    private PspPaymentResponse lookup(String paymentId) {
        try {
            return psp.findByClientReference(paymentId);
        } catch (ActivityFailure e) {
            log.warn("Lookup of {} at the provider failed, will try again: {}", paymentId, e.getCause().getMessage());
            return null;
        }
    }

    private PspPaymentResponse poll(String reference) {
        try {
            PspPaymentResponse res = psp.fetchStatus(reference);
            referenceUnknown = false;
            return res;
        } catch (ActivityFailure e) {
            referenceUnknown = e.getCause() instanceof ApplicationFailure af
                    && PspActivitiesImpl.UNKNOWN_PAYMENT.equals(af.getType());
            log.warn("Checking {} at the provider failed, will try again: {}", reference, e.getCause().getMessage());
            return null;
        }
    }

    @Override
    public void accept() {
        if (acceptable && resolveNote == null && refundId == null) {
            acceptRequested = true;
        }
    }

    @Override
    public void resolve(String note) {
        if (!acceptRequested && resolveNote == null && refundId == null) {
            resolveNote = note == null ? "" : note;
        }
    }

    @Override
    public void refund(String refundId, String note) {
        if (acceptable && !acceptRequested && resolveNote == null && this.refundId == null && !failedRefunds.contains(refundId)) {
            this.refundId = refundId;
            this.refundNote = note;
        }
    }

    @Override
    public String phase() {
        return phase;
    }

    private static long now() {
        return Workflow.currentTimeMillis();
    }
}
