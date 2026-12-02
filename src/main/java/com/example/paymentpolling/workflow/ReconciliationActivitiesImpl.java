package com.example.paymentpolling.workflow;

import com.example.paymentpolling.metrics.PaymentMetrics;
import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.reconciliation.ReconciliationRepository;
import com.example.paymentpolling.reconciliation.ReconciliationStatus;
import io.temporal.activity.Activity;
import io.temporal.failure.ApplicationFailure;
import io.temporal.spring.boot.ActivityImpl;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ActivityImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class ReconciliationActivitiesImpl implements ReconciliationActivities {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationActivitiesImpl.class);

    private final ReconciliationRepository reconciliations;
    private final PaymentRepository payments;
    private final TransactionTemplate tx;
    private final PaymentMetrics metrics;

    public ReconciliationActivitiesImpl(ReconciliationRepository reconciliations, PaymentRepository payments,
                                        TransactionTemplate tx, PaymentMetrics metrics) {
        this.reconciliations = reconciliations;
        this.payments = payments;
        this.tx = tx;
        this.metrics = metrics;
    }

    @Override
    public void begin(String paymentId, String pspReference) {
        tx.execute(s -> reconciliations.insertIfAbsent(UUID.fromString(paymentId), pspReference, Instant.now()));
    }

    @Override
    public void recordOutcome(String paymentId, ReconciliationStatus status, String providerStatus, String pspReference,
                              String detail) {
        Instant now = Instant.now();
        int updated = tx.execute(s -> reconciliations.recordOutcome(UUID.fromString(paymentId), status, providerStatus,
                pspReference, detail, now, status.isOpen() ? null : now));
        if (updated == 1) {
            metrics.reconciliationOutcome(status);
            log.info("Reconciliation of {}: {} (provider: {})", paymentId, status, providerStatus);
        }
    }

    @Override
    public boolean acceptLateSuccess(String paymentId) {
        return acceptLateSuccess(paymentId, Activity.getExecutionContext().getInfo().getWorkflowId());
    }

    /** Same retry-safety as {@link PaymentActivitiesImpl#finalizePayment}: finalizedBy tells our own commit apart. */
    boolean acceptLateSuccess(String paymentId, String finalizer) {
        UUID id = UUID.fromString(paymentId);
        Instant now = Instant.now();
        Accept result = tx.execute(s -> {
            if (payments.acceptLateSuccess(id, now, finalizer) == 1) {
                reconciliations.close(id, ReconciliationStatus.ACCEPTED, "Provider settled after expiry; accepted", now);
                return Accept.CHANGED;
            }
            Payment p = payments.findById(id).orElseThrow(() -> ApplicationFailure.newNonRetryableFailure(
                    "Payment " + id + " does not exist", PaymentActivitiesImpl.PAYMENT_NOT_FOUND));
            if (p.getStatus() == PaymentStatus.SUCCEEDED && finalizer.equals(p.getFinalizedBy())) {
                return Accept.ALREADY_DONE_BY_US; // retry after a lost result: both rows were updated then
            }
            // No longer EXPIRED (changed by someone else): nothing to accept, but don't leave it open forever.
            reconciliations.close(id, ReconciliationStatus.RESOLVED, "Not accepted: payment was already " + p.getStatus(), now);
            return Accept.NOT_OURS;
        });
        if (result == Accept.CHANGED) {
            metrics.reconciliationOutcome(ReconciliationStatus.ACCEPTED);
            log.warn("Payment {} accepted after late settlement: EXPIRED -> SUCCEEDED", paymentId);
        }
        return result != Accept.NOT_OURS;
    }

    private enum Accept { CHANGED, ALREADY_DONE_BY_US, NOT_OURS }

    @Override
    public void resolve(String paymentId, String note) {
        int updated = tx.execute(s -> reconciliations.close(UUID.fromString(paymentId), ReconciliationStatus.RESOLVED, note,
                Instant.now()));
        if (updated == 1) {
            metrics.reconciliationOutcome(ReconciliationStatus.RESOLVED);
            log.info("Reconciliation of {} resolved: {}", paymentId, note);
        }
    }
}
