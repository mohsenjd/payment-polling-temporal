package com.example.paymentpolling.workflow;

import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.payment.PaymentRepository;
import io.temporal.activity.Activity;
import com.example.paymentpolling.payment.PaymentStatus;
import io.temporal.failure.ApplicationFailure;
import io.temporal.spring.boot.ActivityImpl;
import com.example.paymentpolling.metrics.PaymentMetrics;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ActivityImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class PaymentActivitiesImpl implements PaymentActivities {

    public static final String PAYMENT_NOT_FOUND = "PaymentNotFound";

    private static final Logger log = LoggerFactory.getLogger(PaymentActivitiesImpl.class);

    private final PaymentRepository payments;
    private final TransactionTemplate tx;
    private final PaymentMetrics metrics;

    public PaymentActivitiesImpl(PaymentRepository payments, TransactionTemplate tx, PaymentMetrics metrics) {
        this.payments = payments;
        this.tx = tx;
        this.metrics = metrics;
    }

    @Override
    public void recordPspReference(String paymentId, String pspReference) {
        UUID id = UUID.fromString(paymentId);
        int updated = tx.execute(s -> payments.setPspReferenceIfMissing(id, pspReference));
        if (updated == 0) {
            requireExists(id);
        }
        log.info("Payment {} submitted to provider as {}", paymentId, pspReference);
    }

    @Override
    public boolean finalizePayment(String paymentId, PaymentStatus status, String reason) {
        // Stable across activity retries and continue-as-new, unique per payment.
        return finalizePayment(paymentId, status, reason, Activity.getExecutionContext().getInfo().getWorkflowId());
    }

    /**
     * A 0-row update has two meanings that need different answers:
     * <ul>
     *   <li>an earlier attempt <em>of this caller</em> committed but its result never reached Temporal
     *       (worker crash, timeout): return true, or the payment would never be notified;</li>
     *   <li>someone else finalized it: return false, they own the notifications.</li>
     * </ul>
     */
    boolean finalizePayment(String paymentId, PaymentStatus status, String reason, String finalizer) {
        UUID id = UUID.fromString(paymentId);
        int updated = tx.execute(s -> payments.finalizeIfPending(id, status, reason, Instant.now(), finalizer));
        if (updated == 1) {
            log.info("Payment {} -> {} (updated)", paymentId, status);
            payments.findById(id).ifPresent(p ->
                    metrics.paymentFinalized(status, Duration.between(p.getCreatedAt(), p.getFinalizedAt())));
            return true;
        }
        Payment p = payments.findById(id).orElseThrow(() -> notFound(id));
        if (finalizer.equals(p.getFinalizedBy())) {
            // The finalized-metric may or may not have been recorded by the lost attempt; it is not repeated
            // here, so a crash in that tiny window under-counts by one rather than double-counting.
            log.warn("Payment {} was already finalized as {} by an earlier attempt of {}; continuing with notifications",
                    paymentId, p.getStatus(), finalizer);
            return true;
        }
        log.info("Payment {} already final as {} (by {}), no-op", paymentId, p.getStatus(), p.getFinalizedBy());
        return false;
    }

    /**
     * A 0-row update must mean "already done", never "row missing". A workflow for a payment we have
     * no record of is a data problem: fail it loudly (visible as Failed in the Temporal UI) rather
     * than polling and notifying about a payment that doesn't exist.
     */
    private void requireExists(UUID id) {
        if (!payments.existsById(id)) {
            throw notFound(id);
        }
    }

    private static ApplicationFailure notFound(UUID id) {
        return ApplicationFailure.newNonRetryableFailure("Payment " + id + " does not exist", PAYMENT_NOT_FOUND);
    }
}
