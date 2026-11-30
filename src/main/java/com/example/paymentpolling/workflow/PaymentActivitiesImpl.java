package com.example.paymentpolling.workflow;

import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import io.temporal.spring.boot.ActivityImpl;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ActivityImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class PaymentActivitiesImpl implements PaymentActivities {

    private static final Logger log = LoggerFactory.getLogger(PaymentActivitiesImpl.class);

    private final PaymentRepository payments;
    private final TransactionTemplate tx;

    public PaymentActivitiesImpl(PaymentRepository payments, TransactionTemplate tx) {
        this.payments = payments;
        this.tx = tx;
    }

    @Override
    public boolean finalizePayment(String paymentId, PaymentStatus status, String reason) {
        int updated = tx.execute(s -> payments.finalizeIfPending(UUID.fromString(paymentId), status, reason, Instant.now()));
        log.info("Payment {} -> {} ({})", paymentId, status, updated == 1 ? "updated" : "already final, no-op");
        return updated == 1;
    }
}
