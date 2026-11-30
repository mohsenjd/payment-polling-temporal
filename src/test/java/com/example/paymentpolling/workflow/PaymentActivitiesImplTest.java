package com.example.paymentpolling.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import io.temporal.failure.ApplicationFailure;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.example.paymentpolling.TestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.temporal.test-server.enabled=true")
class PaymentActivitiesImplTest {

    @Autowired PaymentActivitiesImpl activities;
    @Autowired PaymentRepository payments;

    @Test
    void finalizeIsIdempotent() {
        Payment p = payments.save(new Payment("m_1", BigDecimal.TEN, "EUR", "a@example.com", "http://x"));
        String id = p.getId().toString();

        activities.recordPspReference(id, "psp_1");
        activities.recordPspReference(id, "psp_1"); // retry: no-op, no error

        assertThat(activities.finalizePayment(id, PaymentStatus.SUCCEEDED, null)).isTrue();
        assertThat(activities.finalizePayment(id, PaymentStatus.SUCCEEDED, null)).isFalse();
        assertThat(payments.findById(p.getId()).orElseThrow().getPspReference()).isEqualTo("psp_1");
    }

    @Test
    void missingPaymentFailsLoudlyInsteadOfNoOp() {
        String unknown = UUID.randomUUID().toString();

        assertThatThrownBy(() -> activities.recordPspReference(unknown, "psp_x"))
                .isInstanceOf(ApplicationFailure.class)
                .satisfies(e -> assertThat(((ApplicationFailure) e).getType()).isEqualTo(PaymentActivitiesImpl.PAYMENT_NOT_FOUND))
                .satisfies(e -> assertThat(((ApplicationFailure) e).isNonRetryable()).isTrue());
        assertThatThrownBy(() -> activities.finalizePayment(unknown, PaymentStatus.FAILED, "x"))
                .isInstanceOf(ApplicationFailure.class);
    }
}
