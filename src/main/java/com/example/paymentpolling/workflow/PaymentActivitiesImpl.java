package com.example.paymentpolling.workflow;

import com.example.paymentpolling.payment.PaymentRepository;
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
        UUID id = UUID.fromString(paymentId);
        int updated = tx.execute(s -> payments.finalizeIfPending(id, status, reason, Instant.now()));
        if (updated == 0) {
            requireExists(id);
        }
        log.info("Payment {} -> {} ({})", paymentId, status, updated == 1 ? "updated" : "already final, no-op");
        if (updated == 1) {
            payments.findById(id).ifPresent(p ->
                    metrics.paymentFinalized(status, Duration.between(p.getCreatedAt(), p.getFinalizedAt())));
        }
        return updated == 1;
    }

    /**
     * A 0-row update must mean "already done", never "row missing". A workflow for a payment we have
     * no record of is a data problem: fail it loudly (visible as Failed in the Temporal UI) rather
     * than polling and notifying about a payment that doesn't exist.
     */
    private void requireExists(UUID id) {
        if (!payments.existsById(id)) {
            throw ApplicationFailure.newNonRetryableFailure("Payment " + id + " does not exist", PAYMENT_NOT_FOUND);
        }
    }
}
