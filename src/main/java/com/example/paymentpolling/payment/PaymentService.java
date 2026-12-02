package com.example.paymentpolling.payment;

import com.example.paymentpolling.config.NotificationProperties;
import com.example.paymentpolling.config.PollingProperties;
import com.example.paymentpolling.metrics.PaymentMetrics;
import com.example.paymentpolling.workflow.PaymentTrackingWorkflow;
import com.example.paymentpolling.workflow.TaskQueues;
import com.example.paymentpolling.workflow.TrackPaymentInput;
import com.example.paymentpolling.workflow.TrackingProgress;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.grpc.Context;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final WorkflowClient workflowClient;
    private final PollingProperties polling;
    private final NotificationProperties notifications;
    private final PaymentMetrics metrics;
    private final String defaultCallbackUrl;
    private final Duration startTimeout;
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("workflow-start-deadline").daemon().factory());

    public PaymentService(PaymentRepository payments, WorkflowClient workflowClient, PollingProperties polling,
                          NotificationProperties notifications, PaymentMetrics metrics,
                          @Value("${demo.default-merchant-callback-url}") String defaultCallbackUrl,
                          @Value("${demo.workflow-start-timeout:3s}") Duration startTimeout) {
        this.payments = payments;
        this.workflowClient = workflowClient;
        this.polling = polling;
        this.notifications = notifications;
        this.metrics = metrics;
        this.defaultCallbackUrl = defaultCallbackUrl;
        this.startTimeout = startTimeout;
    }

    /**
     * Saves the payment and starts its workflow. The workflow, not this method, talks to the provider,
     * so nothing can exist at the provider without a tracker.
     *
     * <p>If starting the workflow fails (Temporal briefly unreachable), the saved row has no provider
     * reference yet and {@link PendingPaymentStarter} starts the workflow later. Nothing has been sent to
     * the provider at that point, so no money can move untracked.
     */
    public Payment create(CreatePaymentRequest req) {
        String callback = Optional.ofNullable(req.merchantCallbackUrl()).filter(s -> !s.isBlank()).orElse(defaultCallbackUrl);
        Payment payment = payments.save(new Payment(req.merchantId(), req.amount(), req.currency().trim().toUpperCase(Locale.ROOT),
                req.customerEmail(), callback));
        metrics.paymentCreated();
        try {
            startTracking(payment);
        } catch (RuntimeException e) {
            log.warn("Could not start workflow for {} now; the starter job will retry: {}", payment.getId(), e.getMessage());
        }
        return payment;
    }

    /**
     * Starts the tracking workflow. Safe to call more than once: the workflow ID is derived from the
     * payment ID, and Temporal rejects a second running workflow with the same ID.
     *
     * @return true if this call started it, false if it was already running
     */
    public boolean startTracking(Payment payment) {
        PaymentTrackingWorkflow workflow = workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId(workflowId(payment.getId()))
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                        .build());
        // Bound the call: by default the client retries for up to a minute when Temporal is unreachable,
        // which would stall the API. Fail fast instead; PendingPaymentStarter picks it up later.
        try (Context.CancellableContext ctx = Context.current().withDeadlineAfter(startTimeout.toMillis(), TimeUnit.MILLISECONDS, deadlines)) {
            ctx.call(() -> WorkflowClient.start(workflow::track,
                    TrackPaymentInput.start(payment.getId(), payment.getAmount(), payment.getCurrency(), polling.toConfig(),
                            notifications.toPolicy())));
            log.info("Tracking workflow started for payment {}", payment.getId());
            return true;
        } catch (WorkflowExecutionAlreadyStarted e) {
            return false;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public Optional<PaymentView> find(UUID id) {
        return payments.findById(id).map(p -> PaymentView.of(p, queryProgress(id)));
    }

    /** What {@link #checkNow} did. {@code status} is the payment's status when it answered (null if unknown). */
    public record CheckNowResult(Outcome outcome, PaymentStatus status) {
        public enum Outcome { SIGNALLED, UNKNOWN_PAYMENT, ALREADY_FINAL, NOT_TRACKED }
    }

    /**
     * Ask the workflow to poll right away instead of waiting for its next timer (e.g. support clicked "refresh").
     * Only a PENDING payment has a running workflow to ask; a final one's workflow has completed.
     */
    public CheckNowResult checkNow(UUID id) {
        Optional<Payment> payment = payments.findById(id);
        if (payment.isEmpty()) {
            return new CheckNowResult(CheckNowResult.Outcome.UNKNOWN_PAYMENT, null);
        }
        if (payment.get().getStatus() != PaymentStatus.PENDING) {
            return new CheckNowResult(CheckNowResult.Outcome.ALREADY_FINAL, payment.get().getStatus());
        }
        try {
            workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class, workflowId(id)).checkNow();
            return new CheckNowResult(CheckNowResult.Outcome.SIGNALLED, PaymentStatus.PENDING);
        } catch (WorkflowNotFoundException e) {
            // Either it finished between our read and the signal, or it was never started
            // (Temporal was down at creation; PendingPaymentStarter will start it).
            PaymentStatus now = payments.findById(id).map(Payment::getStatus).orElse(PaymentStatus.PENDING);
            return now == PaymentStatus.PENDING
                    ? new CheckNowResult(CheckNowResult.Outcome.NOT_TRACKED, now)
                    : new CheckNowResult(CheckNowResult.Outcome.ALREADY_FINAL, now);
        }
    }

    private TrackingProgress queryProgress(UUID id) {
        try {
            return workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class, workflowId(id)).progress();
        } catch (Exception e) {
            // Query can fail if the workflow isn't started yet, was archived, or no worker is up; the DB row is still authoritative.
            log.debug("Could not query workflow for {}: {}", id, e.getMessage());
            return null;
        }
    }

    public static String workflowId(UUID paymentId) {
        return "payment-" + paymentId;
    }
}
