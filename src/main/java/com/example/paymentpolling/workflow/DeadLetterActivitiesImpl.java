package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.DeadLetter;
import com.example.paymentpolling.deadletter.DeadLetterRepository;
import com.example.paymentpolling.deadletter.DeadLetterStatus;
import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.metrics.PaymentMetrics;
import io.temporal.failure.ApplicationFailure;
import io.temporal.spring.boot.ActivityImpl;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ActivityImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class DeadLetterActivitiesImpl implements DeadLetterActivities {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterActivitiesImpl.class);

    private final DeadLetterRepository deadLetters;
    private final TransactionTemplate tx;
    private final PaymentMetrics metrics;

    public DeadLetterActivitiesImpl(DeadLetterRepository deadLetters, TransactionTemplate tx, PaymentMetrics metrics) {
        this.deadLetters = deadLetters;
        this.tx = tx;
        this.metrics = metrics;
    }

    @Override
    public String recordDeadLetter(String paymentId, NotificationChannel channel, String error) {
        return record(paymentId, null, null, channel, error);
    }

    @Override
    public String recordRefundDeadLetter(String paymentId, String refundId, NotificationChannel channel, String error) {
        return record(paymentId, refundId, null, channel, error);
    }

    @Override
    public String recordChargebackDeadLetter(String paymentId, String chargebackId, NotificationChannel channel, String error) {
        return record(paymentId, null, chargebackId, channel, error);
    }

    private String record(String paymentId, String refundId, String chargebackId, NotificationChannel channel, String error) {
        UUID pid = UUID.fromString(paymentId);
        UUID rid = refundId == null ? null : UUID.fromString(refundId);
        UUID cid = chargebackId == null ? null : UUID.fromString(chargebackId);
        // Find-or-create: an activity retry after a commit finds the row instead of adding a second one
        // (the partial unique index on (payment_id, channel, refund_id) WHERE status='OPEN' backs this up).
        var open = rid != null ? deadLetters.findByRefundIdAndChannelAndStatus(rid, channel, DeadLetterStatus.OPEN)
                : cid != null ? deadLetters.findByChargebackIdAndChannelAndStatus(cid, channel, DeadLetterStatus.OPEN)
                : deadLetters.findByPaymentIdAndChannelAndRefundIdIsNullAndChargebackIdIsNullAndStatus(pid, channel, DeadLetterStatus.OPEN);
        var result = tx.execute(s -> open
                .map(existing -> {
                    existing.failedAgain(error);
                    return new Object[] {existing.getId(), false};
                })
                .orElseGet(() -> new Object[] {deadLetters.save(new DeadLetter(pid, rid, cid, channel, error)).getId(), true}));
        UUID id = (UUID) result[0];
        if ((boolean) result[1]) {
            metrics.deadLetterCreated(channel);
            log.error("Dead letter {}: {} for payment {}{} gave up: {}", id, channel, paymentId,
                    rid != null ? " (refund " + rid + ")" : cid != null ? " (chargeback " + cid + ")" : "", error);
        }
        return id.toString();
    }

    @Override
    public void markReplayed(String deadLetterId) {
        tx.executeWithoutResult(s -> load(deadLetterId).replayed());
        metrics.deadLetterReplay("delivered");
        log.info("Dead letter {} replayed successfully", deadLetterId);
    }

    @Override
    public void markReplayFailed(String deadLetterId, String error) {
        tx.executeWithoutResult(s -> load(deadLetterId).replayFailed(error));
        metrics.deadLetterReplay("failed");
        log.warn("Replay of dead letter {} failed again: {}", deadLetterId, error);
    }

    private DeadLetter load(String id) {
        return deadLetters.findById(UUID.fromString(id))
                .orElseThrow(() -> ApplicationFailure.newNonRetryableFailure("No dead letter " + id, "NotFound"));
    }
}
