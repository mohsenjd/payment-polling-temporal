package com.example.paymentpolling.payment;

import org.springframework.transaction.support.TransactionTemplate;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.config.NotificationProperties;
import com.example.paymentpolling.config.PollingProperties;
import com.example.paymentpolling.metrics.PaymentMetrics;
import com.example.paymentpolling.workflow.PaymentTrackingWorkflow;
import com.example.paymentpolling.workflow.TaskQueues;
import com.example.paymentpolling.workflow.TrackPaymentInput;
import com.example.paymentpolling.workflow.TrackingProgress;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowOptions;
import io.grpc.Context;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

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

    private final AuditTrail audit;
    private final TransactionTemplate tx;

    private final com.example.paymentpolling.chargeback.ChargebackStore chargebacks;

    public PaymentService(PaymentRepository payments, WorkflowClient workflowClient, PollingProperties polling,
                          NotificationProperties notifications, PaymentMetrics metrics,
                          @Value("${demo.default-merchant-callback-url}") String defaultCallbackUrl,
                          @Value("${demo.workflow-start-timeout:3s}") Duration startTimeout,
                          AuditTrail audit, TransactionTemplate tx,
                          com.example.paymentpolling.chargeback.ChargebackStore chargebacks) {
        this.chargebacks = chargebacks;
        this.audit = audit;
        this.tx = tx;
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
    /** @param replayed true if the Idempotency-Key matched an earlier identical request and nothing new was created */
    public record CreateResult(Payment payment, boolean replayed) {
    }

    /** The Idempotency-Key was already used by this merchant for a different request. */
    public static class IdempotencyKeyReusedException extends RuntimeException {
        public IdempotencyKeyReusedException() {
            super("This Idempotency-Key was already used for a different request");
        }
    }

    /**
     * Creates a payment, or with an {@code idempotencyKey} the merchant already used for the same request,
     * returns that payment instead of creating a second one (the client retried, e.g. after a timeout).
     *
     * @throws IdempotencyKeyReusedException if the key was used for a different request
     */
    public CreateResult create(CreatePaymentRequest req, String idempotencyKey) {
        // Without one, null: sent to the merchant's URL as it is at send time (GET/PUT /api/webhook). The hash still
        // uses the app default there, as before, so keys used before this change replay the same way.
        String callback = Optional.ofNullable(req.merchantCallbackUrl()).filter(s -> !s.isBlank()).orElse(null);
        String currency = req.currency().trim().toUpperCase(Locale.ROOT);
        String hash = idempotencyKey == null ? null : requestHash(req, currency, callback == null ? defaultCallbackUrl : callback);

        if (idempotencyKey != null) {
            Optional<Payment> earlier = payments.findByMerchantIdAndIdempotencyKey(req.merchantId(), idempotencyKey);
            if (earlier.isPresent()) {
                return replay(earlier.get(), hash);
            }
        }
        Payment payment;
        try {
            payment = payments.saveAndFlush(new Payment(req.merchantId(), req.amount(), currency, req.customerEmail(),
                    callback, idempotencyKey, hash));
        } catch (DataIntegrityViolationException e) {
            // A concurrent request with the same key inserted first (unique index): answer with its payment.
            if (idempotencyKey == null) {
                throw e;
            }
            return replay(payments.findByMerchantIdAndIdempotencyKey(req.merchantId(), idempotencyKey).orElseThrow(() -> e), hash);
        }
        metrics.paymentCreated();
        try {
            startTracking(payment);
        } catch (RuntimeException e) {
            log.warn("Could not start workflow for {} now; the starter job will retry: {}", payment.getId(), e.getMessage());
        }
        return new CreateResult(payment, false);
    }

    /**
     * Nothing else to do on a replay: the first request saved the row, and if it could not start the
     * workflow, {@link PendingPaymentStarter} will.
     */
    private static CreateResult replay(Payment earlier, String hash) {
        if (!earlier.getRequestHash().equals(hash)) {
            throw new IdempotencyKeyReusedException();
        }
        log.info("Idempotent replay of payment {} (key {})", earlier.getId(), earlier.getIdempotencyKey());
        return new CreateResult(earlier, true);
    }

    /** Same hash for the same payment however it is written: 25 = 25.00, eur = EUR, omitted callback = default. */
    static String requestHash(CreatePaymentRequest req, String currency, String callback) {
        String canonical = String.join("\n", req.merchantId(), req.amount().stripTrailingZeros().toPlainString(), currency,
                req.customerEmail(), callback);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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

    /** A page of payments plus the cursor for the next one (null on the last page). */
    public record PaymentPage(List<PaymentView> items, String nextCursor) {
    }

    /**
     * Newest first. Answered from Postgres only: {@code tracking} is null for every item, since querying each
     * workflow would cost a Temporal round trip per row (fetch one payment for its live progress).
     */
    public PaymentPage list(String merchantId, PaymentStatus status, int limit, String cursor) {
        PageCursor after = cursor == null ? null : PageCursor.decode(cursor);
        List<Payment> rows = payments.pageForMerchant(merchantId, status == null ? null : status.name(),
                after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1);
        boolean more = rows.size() > limit;
        List<Payment> page = more ? rows.subList(0, limit) : rows;
        String next = more ? PageCursor.of(page.get(page.size() - 1)).encode() : null;
        var charged = chargebacks.forPayments(page.stream().map(Payment::getId).toList());
        return new PaymentPage(page.stream().map(p -> PaymentView.of(p, null, charged.get(p.getId()))).toList(), next);
    }

    /** Opaque to clients: base64url of "<createdAt>|<id>" of the last item on the previous page. */
    record PageCursor(Instant createdAt, UUID id) {
        static PageCursor of(Payment p) {
            return new PageCursor(p.getCreatedAt(), p.getId());
        }

        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        static PageCursor decode(String cursor) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", 2);
                return new PageCursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
            } catch (RuntimeException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid cursor: pass back nextCursor unchanged");
            }
        }
    }

    public Optional<String> merchantOf(UUID id) {
        return payments.findById(id).map(Payment::getMerchantId);
    }

    public Optional<PaymentView> find(UUID id) {
        return payments.findById(id).map(p -> PaymentView.of(p, progress(p), chargebacks.forPayment(id).orElse(null)));
    }

    /** What a signal to the payment's workflow did. {@code status} is the payment's status then (null if unknown). */
    public record SignalResult(Outcome outcome, PaymentStatus status) {
        public enum Outcome { SIGNALLED, UNKNOWN_PAYMENT, ALREADY_FINAL, NOT_TRACKED }
    }

    /**
     * Ask the workflow to poll right away instead of waiting for its next timer (e.g. support clicked "refresh").
     */
    public SignalResult checkNow(UUID id) {
        return signalIfPending(id, PaymentTrackingWorkflow::checkNow);
    }

    /**
     * Ask the workflow to cancel the payment at the provider. Asynchronous: the provider decides, and GET shows the
     * outcome (CANCELED, or the status it had already settled at).
     */
    public SignalResult cancel(UUID id, Actor actor) {
        // The audit event commits only if the signal went out, and the signal only goes out if recording can happen.
        return tx.execute(s -> {
            SignalResult result = signalIfPending(id, wf -> wf.cancel(actor.describe()));
            if (result.outcome() == SignalResult.Outcome.SIGNALLED) {
                audit.record(AuditEvent.of(actor, AuditAction.PAYMENT_CANCEL_REQUESTED).payment(id)
                        .merchant(merchantOf(id).orElse(null)));
            }
            return result;
        });
    }

    /** Only a PENDING payment has a running workflow to signal; a final one's workflow has completed. */
    private SignalResult signalIfPending(UUID id, java.util.function.Consumer<PaymentTrackingWorkflow> signal) {
        Optional<Payment> payment = payments.findById(id);
        if (payment.isEmpty()) {
            return new SignalResult(SignalResult.Outcome.UNKNOWN_PAYMENT, null);
        }
        if (payment.get().getStatus() != PaymentStatus.PENDING) {
            return new SignalResult(SignalResult.Outcome.ALREADY_FINAL, payment.get().getStatus());
        }
        try {
            signal.accept(workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class, workflowId(id)));
            return new SignalResult(SignalResult.Outcome.SIGNALLED, PaymentStatus.PENDING);
        } catch (WorkflowNotFoundException e) {
            // Either it finished between our read and the signal, or it was never started
            // (Temporal was down at creation; PendingPaymentStarter will start it).
            PaymentStatus now = payments.findById(id).map(Payment::getStatus).orElse(PaymentStatus.PENDING);
            return now == PaymentStatus.PENDING
                    ? new SignalResult(SignalResult.Outcome.NOT_TRACKED, now)
                    : new SignalResult(SignalResult.Outcome.ALREADY_FINAL, now);
        }
    }

    /**
     * Live progress, queried from the workflow while it is still running: polling, or for a final payment, still
     * sending notifications. Once the workflow has completed, a query would make a worker replay its whole history
     * (and hang until timeout if no worker is up) to report something that can no longer change, so a final
     * payment's progress is only queried after a cheap server-side check that the workflow is still running.
     */
    private TrackingProgress progress(Payment p) {
        PaymentTrackingWorkflow workflow = workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class, workflowId(p.getId()));
        UUID id = p.getId();
        try {
            if (p.getStatus() != PaymentStatus.PENDING
                    && WorkflowStub.fromTyped(workflow).describe().getStatus() != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING) {
                return null;
            }
            return workflow.progress();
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
