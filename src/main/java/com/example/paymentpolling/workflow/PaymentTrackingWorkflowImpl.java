package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.psp.PspPaymentResponse;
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

/**
 * The polling loop. Everything here is deterministic workflow code: time comes from
 * {@link Workflow#currentTimeMillis()}, waiting is a durable timer, and all I/O happens in activities.
 * If the worker crashes mid-wait, another worker picks the workflow up and the timer still fires on time.
 */
@WorkflowImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class PaymentTrackingWorkflowImpl implements PaymentTrackingWorkflow {

    private static final Logger log = Workflow.getLogger(PaymentTrackingWorkflowImpl.class);

    /** Version marker: workflows that polled before this change keep polling an unknown reference until the deadline. */
    static final String STOP_ON_UNKNOWN_REFERENCE = "stop-on-unknown-reference";

    /** One "poll" = up to ~1 minute of quick retries for transient provider errors. */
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

    private final PaymentActivities payments = Workflow.newActivityStub(PaymentActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .setStartToCloseTimeout(Duration.ofSeconds(10))
                    .build()); // default retry policy: retry until it works (DB blips)

    private final DeadLetterActivities deadLetters = Workflow.newActivityStub(DeadLetterActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .setStartToCloseTimeout(Duration.ofSeconds(10))
                    .build());

    /** Merchant endpoints go down: keep trying with backoff for the policy's window (1 day by default), then dead-letter. */
    private NotificationPolicy notificationPolicy;

    private boolean checkNowRequested;
    private PspPaymentResponse pushedUpdate;
    private int providerUpdates;
    private String phase = "STARTING";
    private int polls;
    private int pollErrors;
    private String lastPspStatus;
    private long nextPollAtMs;
    private int unknownInARow;
    private boolean cancelRequested;
    private String cancelRequestedBy;

    @Override
    public void track(TrackPaymentInput in) {
        PollingConfig cfg = in.config();
        notificationPolicy = in.notifications();
        long deadline = in.deadlineEpochMs() > 0 ? in.deadlineEpochMs() : now() + cfg.timeoutMs();
        long interval = in.nextIntervalMs() > 0 ? in.nextIntervalMs() : cfg.initialIntervalMs();
        polls = in.pollsSoFar();
        int pollsThisRun = 0;

        String pspReference = in.pspReference();
        if (pspReference == null) {
            pspReference = submit(in, deadline);
            if (pspReference == null) {
                return; // rejected or never reached; already finalized and notified
            }
        }

        // First run: wait firstPollDelay (0 in per-payment mode). After continue-as-new: poll right away.
        long wait = in.pollsSoFar() == 0 && in.nextIntervalMs() == 0 ? cfg.firstPollDelayMs() : 0;
        while (true) {
            if (wait > 0 && now() < deadline) {
                long sleep = Math.min(wait, deadline - now());
                nextPollAtMs = now() + sleep;
                // Durable timer that wakes up early on checkNow() or on an update from the changes feed.
                Workflow.await(Duration.ofMillis(sleep), () -> checkNowRequested || pushedUpdate != null);
                checkNowRequested = false;
            }

            PspPaymentResponse res;
            if (pushedUpdate != null) {
                res = pushedUpdate; // learned from the bulk feed: no need to call the provider
                pushedUpdate = null;
            } else {
                // A pending cancel replaces the poll: its answer is the payment's status too.
                res = askProvider(pspReference, cancelRequested);
                pollsThisRun++;
            }

            if (res != null && res.status().isFinal()) {
                PaymentStatus status = switch (res.status()) {
                    case SUCCEEDED -> PaymentStatus.SUCCEEDED; // also when our cancel came too late: money moved
                    case CANCELED -> PaymentStatus.CANCELED;
                    default -> PaymentStatus.FAILED;
                };
                String reason = status != PaymentStatus.CANCELED ? res.declineReason()
                        : cancelRequestedBy != null ? "Canceled at the request of " + cancelRequestedBy
                        : "Canceled at the provider";
                complete(in.paymentId(), status, reason);
                return;
            }

            // The provider keeps saying it has no such payment: further polls won't change that. Stop early as
            // EXPIRED (not FAILED: we can't prove no money moved), which hands it to reconciliation.
            if (unknownInARow >= cfg.effectiveUnknownReferenceLimit()
                    && Workflow.getVersion(STOP_ON_UNKNOWN_REFERENCE, Workflow.DEFAULT_VERSION, 1) >= 1) {
                complete(in.paymentId(), PaymentStatus.EXPIRED, "Provider does not recognise reference " + pspReference
                        + " (" + unknownInARow + " checks in a row)");
                return;
            }

            if (now() >= deadline) {
                complete(in.paymentId(), PaymentStatus.EXPIRED,
                        "No final status from provider within " + Duration.ofMillis(cfg.timeoutMs()));
                return;
            }

            // Keep event history bounded for payments that stay pending a long time.
            // Not while a cancel is pending: the request would be lost with this run's state. The deadline bounds it.
            if (pollsThisRun >= cfg.pollsBeforeContinueAsNew() && !cancelRequested) {
                log.info("Continuing as new after {} polls", polls);
                Workflow.continueAsNew(in.continueWith(pspReference, deadline, interval, polls));
            }

            wait = interval;
            interval = Math.min((long) (interval * cfg.backoffCoefficient()), cfg.maxIntervalMs());
        }
    }

    /**
     * Step 1: create the payment at the provider. This runs inside the workflow, so if the app
     * crashes right after the provider accepted it, the activity is retried with the same
     * idempotency key and we still learn the reference. Returns null if the payment was finalized instead.
     */
    private String submit(TrackPaymentInput in, long deadline) {
        phase = "SUBMITTING";
        // Keep retrying transient errors (provider down, 5xx, 429) until the overall deadline.
        PspActivities submitter = Workflow.newActivityStub(PspActivities.class,
                ActivityOptions.newBuilder()
                        .setTaskQueue(TaskQueues.PSP_POLLING)
                        .setStartToCloseTimeout(Duration.ofSeconds(15))
                        .setScheduleToCloseTimeout(Duration.ofMillis(Math.max(1, deadline - now())))
                        .setRetryOptions(RetryOptions.newBuilder()
                                .setInitialInterval(Duration.ofSeconds(1))
                                .setBackoffCoefficient(2.0)
                                .setMaximumInterval(Duration.ofMinutes(1))
                                .setDoNotRetry(PspActivitiesImpl.REJECTED)
                                .build())
                        .build());
        String reference;
        try {
            reference = submitter.createPayment(in.paymentId(), in.amount(), in.currency());
        } catch (ActivityFailure e) {
            boolean rejected = e.getCause() instanceof ApplicationFailure af && PspActivitiesImpl.REJECTED.equals(af.getType());
            if (rejected) {
                complete(in.paymentId(), PaymentStatus.FAILED, "Rejected by provider: " + ((ApplicationFailure) e.getCause()).getOriginalMessage());
            } else {
                // We don't know whether the provider has it. EXPIRED (not FAILED) flags it for reconciliation.
                complete(in.paymentId(), PaymentStatus.EXPIRED, "Could not submit to provider before deadline");
            }
            return null;
        }
        payments.recordPspReference(in.paymentId(), reference);
        phase = "POLLING";
        return reference;
    }

    /**
     * Polls, or with {@code cancel} asks the provider to cancel; either way the answer is the payment's status.
     * Returns null when the provider could not be reached even after retries, or said it doesn't know the reference;
     * the loop tries again later. Only an actual answer resets the run of "unknown" replies; outages don't.
     */
    private PspPaymentResponse askProvider(String pspReference, boolean cancel) {
        try {
            PspPaymentResponse res = cancel ? psp.cancelPayment(pspReference) : psp.fetchStatus(pspReference);
            if (cancel) {
                log.info("Asked the provider to cancel {}: now {}", pspReference, res.status());
            }
            polls++;
            unknownInARow = 0;
            lastPspStatus = res.status().name();
            return res;
        } catch (ActivityFailure e) {
            pollErrors++;
            if (e.getCause() instanceof ApplicationFailure af && PspActivitiesImpl.UNKNOWN_PAYMENT.equals(af.getType())) {
                unknownInARow++;
                lastPspStatus = "UNKNOWN_REFERENCE";
                log.warn("Provider does not know {} ({} in a row)", pspReference, unknownInARow);
                return null;
            }
            lastPspStatus = "POLL_ERROR";
            log.warn("Polling {} failed after retries, will try again on schedule: {}", pspReference, e.getCause().getMessage());
            return null;
        }
    }

    private void complete(String paymentId, PaymentStatus status, String reason) {
        phase = "FINALIZING";
        nextPollAtMs = 0;
        boolean changed = payments.finalizePayment(paymentId, status, reason);
        if (!changed) {
            // Someone else (e.g. an ops tool) already finalized it and owns the notifications.
            phase = "DONE";
            return;
        }

        phase = "NOTIFYING";
        // Independent side effects run in parallel and retry independently:
        // a down merchant endpoint never delays or repeats the customer email.
        NotificationActivities notifications = Notifications.stub(notificationPolicy);
        Promise<Void> email = Async.procedure(notifications::sendCustomerEmail, paymentId);
        Promise<Void> merchant = Async.procedure(notifications::notifyMerchant, paymentId);
        awaitOrDeadLetter(email, NotificationChannel.CUSTOMER_EMAIL, paymentId);
        awaitOrDeadLetter(merchant, NotificationChannel.MERCHANT_WEBHOOK, paymentId);
        phase = "DONE";
    }

    /**
     * Retries exhausted: park the notification in the dead-letter table (alerted on via the
     * dead_letters_open metric) for replay or manual resolution, instead of failing the payment workflow.
     */
    private void awaitOrDeadLetter(Promise<Void> p, NotificationChannel channel, String paymentId) {
        try {
            p.get();
        } catch (ActivityFailure e) {
            log.error("Giving up on {} for payment {}; dead-lettering it", channel, paymentId);
            deadLetters.recordDeadLetter(paymentId, channel, Notifications.describe(e));
        }
    }

    @Override
    public void checkNow() {
        checkNowRequested = true;
    }

    @Override
    public void cancel(String requestedBy) {
        if (!cancelRequested) {
            cancelRequested = true;
            cancelRequestedBy = requestedBy;
        }
        checkNowRequested = true; // wake the timer: cancel now rather than at the next poll
    }

    @Override
    public void providerUpdate(PspPaymentResponse update) {
        providerUpdates++;
        lastPspStatus = update.status().name();
        if (update.status().isFinal()) {
            pushedUpdate = update; // non-final updates change nothing for us; keep waiting
        }
    }

    @Override
    public TrackingProgress progress() {
        boolean canceling = cancelRequested && (phase.equals("STARTING") || phase.equals("SUBMITTING") || phase.equals("POLLING"));
        return new TrackingProgress(canceling ? "CANCELING" : phase, polls, pollErrors, providerUpdates, lastPspStatus,
                nextPollAtMs == 0 ? null : Instant.ofEpochMilli(nextPollAtMs).toString());
    }

    private static long now() {
        return Workflow.currentTimeMillis();
    }
}
