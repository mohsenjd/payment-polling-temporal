package com.example.paymentpolling.reconciliation;

import org.springframework.transaction.support.TransactionTemplate;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.refund.Refund;
import com.example.paymentpolling.refund.RefundService;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.workflow.ReconciliationWorkflow;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowNotFoundException;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Ops decisions are signals to the reconciliation workflow, which is waiting for them; it then makes the
 * change durably (with retries, and with notifications for an accepted payment). The record updates a moment later.
 */
@Service
public class ReconciliationService {

    private final ReconciliationRepository reconciliations;
    private final WorkflowClient client;

    private final PaymentRepository payments;
    private final AuditTrail audit;
    private final TransactionTemplate tx;
    private final RefundService refunds;

    /** Kept with the refund and shown to the customer in the refund email. */
    static final String REFUND_REASON = "Your payment went through after it had timed out, so we refunded it";

    public ReconciliationService(ReconciliationRepository reconciliations, WorkflowClient client, PaymentRepository payments,
                                 AuditTrail audit, TransactionTemplate tx, RefundService refunds) {
        this.refunds = refunds;
        this.reconciliations = reconciliations;
        this.client = client;
        this.payments = payments;
        this.audit = audit;
        this.tx = tx;
    }

    public List<Reconciliation> list(ReconciliationStatus status) {
        return status == null ? reconciliations.findTop200ByOrderByCreatedAtDesc()
                : reconciliations.findTop200ByStatusOrderByCreatedAtDesc(status);
    }

    public Reconciliation get(UUID paymentId) {
        return reconciliations.findById(paymentId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /** Keep the sale: the payment becomes SUCCEEDED and customer and merchant are told. Only for a late success. */
    public void accept(UUID paymentId, Actor actor) {
        Reconciliation r = requireNeedsAction(paymentId);
        if (!"SUCCEEDED".equals(r.getProviderStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only a payment the provider settled can be accepted; provider status is " + r.getProviderStatus()
                            + ". Check with the provider, then resolve it with a note.");
        }
        // Recorded first, in a transaction that commits only if the signal goes out: no event without the action.
        tx.executeWithoutResult(s -> {
            audit.record(AuditEvent.of(actor, AuditAction.LATE_SUCCESS_ACCEPTED).payment(paymentId).merchant(merchantOf(paymentId)));
            signal(paymentId, ReconciliationWorkflow::accept);
        });
    }

    /** Close it with a note, e.g. "refunded at provider, ref re_123". */
    public void resolve(UUID paymentId, String note, Actor actor) {
        if (note == null || note.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A note saying what was done is required");
        }
        requireNeedsAction(paymentId);
        String cleaned = note.strip();
        tx.executeWithoutResult(s -> {
            audit.record(AuditEvent.of(actor, AuditAction.RECONCILIATION_RESOLVED).payment(paymentId)
                    .merchant(merchantOf(paymentId)).detail("note", cleaned));
            signal(paymentId, wf -> wf.resolve(cleaned));
        });
    }

    public record RefundResult(Refund refund, boolean replayed) {
    }

    /**
     * Give the money back: a full refund through the normal refund flow (provider call, polling, customer email,
     * merchant webhook), then the case closes as REFUNDED once the refund settled, or goes back to NEEDS_ACTION if
     * it failed. Only for a late success. Safe to retry: while the case is open, an existing pending or settled
     * refund of the payment is reused rather than a second one made, and the workflow is told again.
     */
    public RefundResult refund(UUID paymentId, String note, Actor actor) {
        String cleaned = note == null || note.isBlank() ? null : note.strip();
        RefundResult result = tx.execute(s -> {
            Payment payment = payments.findByIdForUpdate(paymentId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            Reconciliation r = get(paymentId);
            if (r.getStatus() == ReconciliationStatus.REFUNDING) {
                return new RefundResult(refunds.find(paymentId, r.getRefundId()).orElseThrow(), true);
            }
            if (r.getStatus() != ReconciliationStatus.NEEDS_ACTION) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Reconciliation is " + r.getStatus() + ", not NEEDS_ACTION");
            }
            if (!"SUCCEEDED".equals(r.getProviderStatus())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Only a payment the provider settled can be refunded from here; provider status is "
                                + r.getProviderStatus() + ". Check with the provider, then resolve it with a note.");
            }
            // An earlier attempt whose signal didn't get through: same refund, tell the workflow again.
            var earlier = refunds.latestCommitted(paymentId);
            if (earlier.isPresent()) {
                return new RefundResult(earlier.get(), true);
            }
            if (payment.getPspReference() == null) {
                payment.assignPspReference(r.getPspReference()); // found by the reconciliation's lookup; the refund needs it
            }
            Refund refund = refunds.createForLateSettlement(payment, REFUND_REASON, actor);
            audit.record(AuditEvent.of(actor, AuditAction.RECONCILIATION_REFUNDED).payment(paymentId)
                    .merchant(payment.getMerchantId()).refund(refund.getId())
                    .detail("amount", refund.getAmount().toPlainString()).detail("note", cleaned));
            return new RefundResult(refund, false);
        });
        if (!result.replayed()) {
            refunds.started(result.refund());
        }
        // After the commit, so the workflow always finds the refund. If this fails, the refund is still made and a
        // retry of this call tells the workflow (above).
        String refundId = result.refund().getId().toString();
        signal(paymentId, wf -> wf.refund(refundId, cleaned));
        return result;
    }

    private String merchantOf(UUID paymentId) {
        return payments.findById(paymentId).map(Payment::getMerchantId).orElse(null);
    }

    private Reconciliation requireNeedsAction(UUID paymentId) {
        Reconciliation r = get(paymentId);
        if (r.getStatus() != ReconciliationStatus.NEEDS_ACTION) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Reconciliation is " + r.getStatus() + ", not NEEDS_ACTION");
        }
        return r;
    }

    private void signal(UUID paymentId, Consumer<ReconciliationWorkflow> signal) {
        try {
            signal.accept(client.newWorkflowStub(ReconciliationWorkflow.class,
                    ReconciliationWorkflow.workflowId(paymentId.toString())));
        } catch (WorkflowNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The reconciliation workflow is no longer running");
        }
    }
}
