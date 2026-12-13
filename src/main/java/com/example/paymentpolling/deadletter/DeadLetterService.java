package com.example.paymentpolling.deadletter;

import org.springframework.transaction.support.TransactionTemplate;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.config.NotificationProperties;
import com.example.paymentpolling.workflow.NotificationReplayWorkflow;
import com.example.paymentpolling.workflow.NotificationReplayWorkflow.ReplayInput;
import com.example.paymentpolling.workflow.TaskQueues;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DeadLetterService {

    private final DeadLetterRepository deadLetters;
    private final WorkflowClient workflowClient;
    private final NotificationProperties notifications;

    private final PaymentRepository payments;
    private final AuditTrail audit;
    private final TransactionTemplate tx;

    public DeadLetterService(DeadLetterRepository deadLetters, WorkflowClient workflowClient,
                             NotificationProperties notifications, PaymentRepository payments, AuditTrail audit,
                             TransactionTemplate tx) {
        this.payments = payments;
        this.audit = audit;
        this.tx = tx;
        this.deadLetters = deadLetters;
        this.workflowClient = workflowClient;
        this.notifications = notifications;
    }

    public List<DeadLetter> list(DeadLetterStatus status) {
        return status == null ? deadLetters.findTop200ByOrderByCreatedAtDesc()
                : deadLetters.findTop200ByStatusOrderByCreatedAtDesc(status);
    }

    public DeadLetter get(UUID id) {
        return deadLetters.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /**
     * Starts a durable replay. The workflow ID is derived from the dead letter, so two clicks on
     * "replay" can't send twice in parallel; after a replay finishes, a new one may be started.
     */
    public void replay(UUID id, Actor actor) {
        DeadLetter dl = requireOpen(get(id));
        tx.executeWithoutResult(s -> {
            audit.record(event(actor, AuditAction.DEAD_LETTER_REPLAY_STARTED, dl)); // rolled back if the start fails
            startReplay(id, dl);
        });
    }

    private void startReplay(UUID id, DeadLetter dl) {
        NotificationReplayWorkflow wf = workflowClient.newWorkflowStub(NotificationReplayWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId(NotificationReplayWorkflow.workflowId(id.toString()))
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                        .build());
        try {
            WorkflowClient.start(wf::replay, new ReplayInput(id.toString(), dl.getPaymentId().toString(), dl.getChannel(),
                    notifications.toPolicy(), dl.getRefundId() == null ? null : dl.getRefundId().toString(),
                    dl.getChargebackId() == null ? null : dl.getChargebackId().toString()));
        } catch (WorkflowExecutionAlreadyStarted e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A replay of this dead letter is already running");
        }
    }

    /** Close without delivering, e.g. the merchant confirmed the status another way. */
    @Transactional
    public DeadLetter resolve(UUID id, String note, Actor actor) {
        DeadLetter dl = requireOpen(get(id));
        dl.resolve(note);
        audit.record(event(actor, AuditAction.DEAD_LETTER_RESOLVED, dl).detail("note", dl.getResolutionNote()));
        return dl;
    }

    private AuditEvent.Builder event(Actor actor, AuditAction action, DeadLetter dl) {
        return AuditEvent.of(actor, action).subject(dl.getId()).payment(dl.getPaymentId()).refund(dl.getRefundId())
                .merchant(payments.findById(dl.getPaymentId()).map(Payment::getMerchantId).orElse(null))
                .detail("channel", dl.getChannel().name()).detail("chargeback", dl.getChargebackId());
    }

    private static DeadLetter requireOpen(DeadLetter dl) {
        if (dl.getStatus() != DeadLetterStatus.OPEN) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Dead letter is " + dl.getStatus());
        }
        return dl;
    }
}
