package com.example.paymentpolling.workflow;

import com.example.paymentpolling.metrics.PaymentMetrics;
import com.example.paymentpolling.refund.Refund;
import com.example.paymentpolling.refund.RefundRepository;
import com.example.paymentpolling.refund.RefundStatus;
import io.temporal.activity.Activity;
import io.temporal.failure.ApplicationFailure;
import io.temporal.spring.boot.ActivityImpl;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ActivityImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class RefundActivitiesImpl implements RefundActivities {

    private static final Logger log = LoggerFactory.getLogger(RefundActivitiesImpl.class);

    private final RefundRepository refunds;
    private final TransactionTemplate tx;
    private final PaymentMetrics metrics;

    public RefundActivitiesImpl(RefundRepository refunds, TransactionTemplate tx, PaymentMetrics metrics) {
        this.refunds = refunds;
        this.tx = tx;
        this.metrics = metrics;
    }

    @Override
    public void recordRefundPspReference(String refundId, String pspReference) {
        UUID id = UUID.fromString(refundId);
        int updated = tx.execute(s -> refunds.setPspReferenceIfMissing(id, pspReference));
        if (updated == 0) {
            load(id);
        }
        log.info("Refund {} sent to provider as {}", refundId, pspReference);
    }

    @Override
    public boolean finalizeRefund(String refundId, RefundStatus status, String reason) {
        return finalizeRefund(refundId, status, reason, Activity.getExecutionContext().getInfo().getWorkflowId());
    }

    /** Same compare-and-set as for payments: a retry that finds its own workflow ID in finalized_by still owns it. */
    boolean finalizeRefund(String refundId, RefundStatus status, String reason, String finalizer) {
        UUID id = UUID.fromString(refundId);
        int updated = tx.execute(s -> refunds.finalizeIfPending(id, status, reason, Instant.now(), finalizer));
        Refund r = load(id);
        if (updated == 1) {
            log.info("Refund {} -> {}", refundId, status);
            metrics.refundFinalized(status, Duration.between(r.getCreatedAt(), r.getFinalizedAt()));
            return true;
        }
        if (finalizer.equals(r.getFinalizedBy())) {
            log.warn("Refund {} was already finalized as {} by an earlier attempt; continuing with notifications", refundId, r.getStatus());
            return true;
        }
        log.info("Refund {} already final as {} (by {}), no-op", refundId, r.getStatus(), r.getFinalizedBy());
        return false;
    }

    private Refund load(UUID id) {
        return refunds.findById(id).orElseThrow(() ->
                ApplicationFailure.newNonRetryableFailure("Refund " + id + " does not exist", PaymentActivitiesImpl.PAYMENT_NOT_FOUND));
    }
}
