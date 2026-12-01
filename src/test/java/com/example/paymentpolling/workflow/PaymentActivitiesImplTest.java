package com.example.paymentpolling.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import io.temporal.failure.ApplicationFailure;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.example.paymentpolling.TestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.temporal.test-server.enabled=true")
class PaymentActivitiesImplTest {

    @Autowired PaymentActivitiesImpl activities;
    @Autowired PaymentRepository payments;
    @Autowired TransactionTemplate tx;

    @Test
    void recordPspReferenceIsIdempotent() {
        Payment p = payments.save(new Payment("m_1", BigDecimal.TEN, "EUR", "a@example.com", "http://x"));
        String id = p.getId().toString();

        activities.recordPspReference(id, "psp_1");
        activities.recordPspReference(id, "psp_1"); // retry: no-op, no error

        assertThat(payments.findById(p.getId()).orElseThrow().getPspReference()).isEqualTo("psp_1");
    }

    /**
     * The first attempt committed, but its result was lost (worker crashed before reporting it), so
     * Temporal retries. The retry must still say "you finalized it", or nobody is ever notified.
     */
    @Test
    void retryAfterLostResultStillOwnsNotifications() {
        Payment p = payments.save(new Payment("m_1", BigDecimal.TEN, "EUR", "a@example.com", "http://x"));
        String id = p.getId().toString();
        String workflowId = "payment-" + id;

        assertThat(activities.finalizePayment(id, PaymentStatus.SUCCEEDED, null, workflowId)).isTrue();
        assertThat(activities.finalizePayment(id, PaymentStatus.SUCCEEDED, null, workflowId)).isTrue();

        var row = payments.findById(p.getId()).orElseThrow();
        assertThat(row.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(row.getFinalizedBy()).isEqualTo(workflowId);
    }

    @Test
    void paymentFinalizedBySomeoneElseIsNotOurs() {
        Payment p = payments.save(new Payment("m_1", BigDecimal.TEN, "EUR", "a@example.com", "http://x"));
        String id = p.getId().toString();

        assertThat(activities.finalizePayment(id, PaymentStatus.FAILED, "cancelled by support", "ops:alice")).isTrue();
        assertThat(activities.finalizePayment(id, PaymentStatus.SUCCEEDED, null, "payment-" + id)).isFalse();

        var row = payments.findById(p.getId()).orElseThrow();
        assertThat(row.getStatus()).isEqualTo(PaymentStatus.FAILED); // first writer wins
        assertThat(row.getFinalizedBy()).isEqualTo("ops:alice");
    }

    /** Rows finalized before the finalized_by column existed must not be claimed by a retry. */
    @Test
    void legacyRowWithoutFinalizerIsNotOurs() {
        Payment p = payments.save(new Payment("m_1", BigDecimal.TEN, "EUR", "a@example.com", "http://x"));
        String id = p.getId().toString();
        tx.executeWithoutResult(s -> payments.finalizeIfPending(p.getId(), PaymentStatus.SUCCEEDED, null, Instant.now(), null));

        assertThat(activities.finalizePayment(id, PaymentStatus.SUCCEEDED, null, "payment-" + id)).isFalse();
    }

    @Test
    void missingPaymentFailsLoudlyInsteadOfNoOp() {
        String unknown = UUID.randomUUID().toString();

        assertThatThrownBy(() -> activities.recordPspReference(unknown, "psp_x"))
                .isInstanceOf(ApplicationFailure.class)
                .satisfies(e -> assertThat(((ApplicationFailure) e).getType()).isEqualTo(PaymentActivitiesImpl.PAYMENT_NOT_FOUND))
                .satisfies(e -> assertThat(((ApplicationFailure) e).isNonRetryable()).isTrue());
        assertThatThrownBy(() -> activities.finalizePayment(unknown, PaymentStatus.FAILED, "x", "payment-" + unknown))
                .isInstanceOf(ApplicationFailure.class)
                .satisfies(e -> assertThat(((ApplicationFailure) e).getType()).isEqualTo(PaymentActivitiesImpl.PAYMENT_NOT_FOUND));
    }
}
