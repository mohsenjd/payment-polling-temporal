package com.example.paymentpolling.refund;

import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.chargeback.ChargebackStore;
import com.example.paymentpolling.config.NotificationProperties;
import com.example.paymentpolling.config.PollingProperties;
import com.example.paymentpolling.metrics.PaymentMetrics;
import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.workflow.RefundInput;
import com.example.paymentpolling.workflow.RefundWorkflow;
import com.example.paymentpolling.workflow.TaskQueues;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Currency;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RefundService {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);

    /** What counts against the payment: a FAILED refund moved no money, so its amount can be refunded again. */
    static final List<RefundStatus> COMMITTED = List.of(RefundStatus.PENDING, RefundStatus.SUCCEEDED);

    private final RefundRepository refunds;
    private final PaymentRepository payments;
    private final TransactionTemplate tx;
    private final WorkflowClient workflowClient;
    private final PollingProperties polling;
    private final NotificationProperties notifications;
    private final PaymentMetrics metrics;

    private final AuditTrail audit;
    private final ChargebackStore chargebacks;

    public RefundService(RefundRepository refunds, PaymentRepository payments, TransactionTemplate tx,
                         WorkflowClient workflowClient, PollingProperties polling, NotificationProperties notifications,
                         PaymentMetrics metrics, AuditTrail audit, ChargebackStore chargebacks) {
        this.audit = audit;
        this.chargebacks = chargebacks;
        this.refunds = refunds;
        this.payments = payments;
        this.tx = tx;
        this.workflowClient = workflowClient;
        this.polling = polling;
        this.notifications = notifications;
        this.metrics = metrics;
    }

    /** Field errors, reported like bean validation's (400 with an {@code errors} map). */
    public static class InvalidRefundException extends RuntimeException {
        private final Map<String, String> errors;

        public InvalidRefundException(String field, String message) {
            super(field + " " + message);
            this.errors = Map.of(field, message);
        }

        public Map<String, String> errors() {
            return errors;
        }
    }

    /** The Idempotency-Key was already used on this payment for a different refund request. */
    public static class IdempotencyKeyReusedException extends RuntimeException {
        public IdempotencyKeyReusedException() {
            super("This Idempotency-Key was already used for a different refund of this payment");
        }
    }

    public record CreateResult(Refund refund, boolean replayed) {
    }

    /** A payment's refunds and what is left to refund. {@code refundable} = amount - refunded - pending. */
    public record RefundSummary(UUID paymentId, BigDecimal paymentAmount, String currency, BigDecimal refunded,
                                BigDecimal pending, BigDecimal refundable, List<RefundView> items) {
    }

    /**
     * Saves a refund and starts its workflow, or with an {@code idempotencyKey} already used for the same request on
     * this payment, returns that refund. The payment row is locked while the amount is checked and the refund saved,
     * so concurrent requests can't together refund more than was paid.
     *
     * @throws ResponseStatusException 404 unknown payment, 409 not refundable (not SUCCEEDED, charged back, or nothing left),
     *                                 422 amount above what's left
     */
    public CreateResult create(UUID paymentId, RefundRequest req, String idempotencyKey, Actor actor) {
        String reason = req.reason() == null || req.reason().isBlank() ? null : req.reason().trim();
        String hash = idempotencyKey == null ? null : requestHash(req.amount(), reason);

        CreateResult result = tx.execute(s -> {
            Payment payment = payments.findByIdForUpdate(paymentId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            if (idempotencyKey != null) {
                Optional<Refund> earlier = refunds.findByPaymentIdAndIdempotencyKey(paymentId, idempotencyKey);
                if (earlier.isPresent()) {
                    if (!earlier.get().getRequestHash().equals(hash)) {
                        throw new IdempotencyKeyReusedException();
                    }
                    return new CreateResult(earlier.get(), true);
                }
            }
            if (payment.getStatus() != PaymentStatus.SUCCEEDED) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Only a succeeded payment can be refunded; this one is " + payment.getStatus());
            }
            return new CreateResult(save(payment, req.amount(), reason, idempotencyKey, hash, actor), false);
        });

        if (!result.replayed()) {
            started(result.refund());
        }
        return result;
    }

    /**
     * A full refund of a payment that is not SUCCEEDED on our side but was paid at the provider: an EXPIRED payment
     * the provider settled late, refunded from its reconciliation. The caller holds the payment row's lock
     * ({@code findByIdForUpdate}) in its transaction and has checked the provider's answer; call {@link #started}
     * after the commit.
     */
    public Refund createForLateSettlement(Payment payment, String reason, Actor actor) {
        if (payment.getStatus() != PaymentStatus.EXPIRED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only an expired payment is refunded from its reconciliation; this one is " + payment.getStatus());
        }
        return save(payment, null, reason, null, null, actor);
    }

    /** The newest of this payment's refunds that moved, or is moving, money (PENDING or SUCCEEDED). */
    public Optional<Refund> latestCommitted(UUID paymentId) {
        return refunds.findByPaymentIdOrderByCreatedAt(paymentId).reversed().stream()
                .filter(r -> COMMITTED.contains(r.getStatus())).findFirst();
    }

    /** After the refund's transaction committed: count it and start its workflow (or leave that to the starter). */
    public void started(Refund refund) {
        metrics.refundRequested();
        try {
            startWorkflow(refund);
        } catch (RuntimeException e) {
            log.warn("Could not start refund workflow for {} now; the starter will retry: {}", refund.getId(), e.getMessage());
        }
    }

    /**
     * Checks the amount against what's left, saves the refund and audits it. Caller holds the payment's lock. A
     * charged-back payment can't be refunded: the customer's bank already returned the money, so a refund would pay
     * them twice.
     */
    private Refund save(Payment payment, BigDecimal requested, String reason, String idempotencyKey, String hash, Actor actor) {
        UUID paymentId = payment.getId();
        chargebacks.forPayment(paymentId).ifPresent(c -> {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This payment was charged back (" + c.amount().toPlainString()
                    + " " + c.currency() + " on " + c.chargedBackAt() + "): the customer already has the money back");
        });
        BigDecimal committed = refunds.sumAmount(paymentId, COMMITTED);
        BigDecimal left = payment.getAmount().subtract(committed);
        if (left.signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Nothing left to refund: "
                    + committed.toPlainString() + " " + payment.getCurrency() + " is already refunded or pending");
        }
        BigDecimal amount = requested == null ? left : validAmount(requested, payment.getCurrency());
        if (amount.compareTo(left) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "At most " + left.toPlainString() + " "
                    + payment.getCurrency() + " can still be refunded (paid " + payment.getAmount().toPlainString()
                    + ", refunded or pending " + committed.toPlainString() + ")");
        }
        Refund refund = refunds.save(new Refund(paymentId, payment.getMerchantId(), amount, payment.getCurrency(),
                reason, actor.describe(), idempotencyKey, hash));
        audit.record(AuditEvent.of(actor, AuditAction.REFUND_REQUESTED).merchant(payment.getMerchantId())
                .payment(paymentId).refund(refund.getId())
                .detail("amount", amount.toPlainString()).detail("currency", payment.getCurrency()).detail("reason", reason));
        return refund;
    }

    private static BigDecimal validAmount(BigDecimal amount, String currency) {
        if (amount.signum() <= 0) {
            throw new InvalidRefundException("amount", "must be greater than 0");
        }
        int digits = Currency.getInstance(currency).getDefaultFractionDigits();
        if (amount.stripTrailingZeros().scale() > Math.max(digits, 0)) {
            throw new InvalidRefundException("amount", "must have at most " + digits + " decimal places in " + currency);
        }
        return amount.setScale(2); // the column's scale; exact, since it has at most 2 decimals here
    }

    static String requestHash(BigDecimal amount, String reason) {
        String canonical = (amount == null ? "" : amount.stripTrailingZeros().toPlainString()) + "\n" + (reason == null ? "" : reason);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Starts the refund's workflow. Idempotent: the workflow ID is derived from the refund ID.
     *
     * @return true if this call started it
     */
    public boolean startWorkflow(Refund refund) {
        Payment payment = payments.findById(refund.getPaymentId()).orElseThrow();
        RefundWorkflow wf = workflowClient.newWorkflowStub(RefundWorkflow.class, WorkflowOptions.newBuilder()
                .setWorkflowId(RefundWorkflow.workflowId(refund.getId().toString()))
                .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                .build());
        try {
            WorkflowClient.start(wf::refund, RefundInput.start(refund.getId().toString(), payment.getId().toString(),
                    payment.getPspReference(), refund.getAmount(), refund.getCurrency(), polling.toConfig(),
                    notifications.toPolicy()));
            log.info("Refund workflow started for refund {} of payment {}", refund.getId(), payment.getId());
            return true;
        } catch (WorkflowExecutionAlreadyStarted e) {
            return false;
        }
    }

    public RefundSummary summary(UUID paymentId) {
        Payment payment = payments.findById(paymentId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        List<Refund> all = refunds.findByPaymentIdOrderByCreatedAt(paymentId);
        BigDecimal refunded = sum(all, RefundStatus.SUCCEEDED);
        BigDecimal pending = sum(all, RefundStatus.PENDING);
        BigDecimal refundable = payment.getStatus() == PaymentStatus.SUCCEEDED && chargebacks.forPayment(paymentId).isEmpty()
                ? payment.getAmount().subtract(refunded).subtract(pending).max(BigDecimal.ZERO) : BigDecimal.ZERO.setScale(2);
        return new RefundSummary(paymentId, payment.getAmount(), payment.getCurrency(), refunded, pending, refundable,
                all.stream().map(RefundView::of).toList());
    }

    public Optional<Refund> find(UUID paymentId, UUID refundId) {
        return refunds.findById(refundId).filter(r -> r.getPaymentId().equals(paymentId));
    }

    private static BigDecimal sum(List<Refund> all, RefundStatus status) {
        return all.stream().filter(r -> r.getStatus() == status).map(Refund::getAmount)
                .reduce(BigDecimal.ZERO.setScale(2), BigDecimal::add);
    }
}
