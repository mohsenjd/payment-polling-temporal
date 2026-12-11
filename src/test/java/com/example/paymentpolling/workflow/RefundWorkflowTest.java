package com.example.paymentpolling.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.psp.PspRefundResponse;
import com.example.paymentpolling.psp.PspRefundStatus;
import com.example.paymentpolling.refund.RefundStatus;
import io.temporal.client.WorkflowOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The real refund workflow against an in-memory Temporal with time skipping; activities are mocks. */
class RefundWorkflowTest {

    private static final PollingConfig CFG = new PollingConfig(0, Duration.ofSeconds(2).toMillis(), 2.0,
            Duration.ofSeconds(30).toMillis(), Duration.ofMinutes(5).toMillis(), 1000, 3);
    private static final NotificationPolicy NOTIFY = new NotificationPolicy(Duration.ofHours(1).toMillis(),
            Duration.ofMinutes(5).toMillis());
    private static final BigDecimal AMOUNT = new BigDecimal("10.00");

    private TestWorkflowEnvironment env;
    private PspActivities psp;
    private RefundActivities refunds;
    private NotificationActivities notifications;
    private DeadLetterActivities deadLetters;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        Worker wf = env.newWorker(TaskQueues.PAYMENT_WORKFLOWS);
        wf.registerWorkflowImplementationTypes(RefundWorkflowImpl.class);
        psp = mock(PspActivities.class, withSettings().withoutAnnotations());
        refunds = mock(RefundActivities.class, withSettings().withoutAnnotations());
        notifications = mock(NotificationActivities.class, withSettings().withoutAnnotations());
        deadLetters = mock(DeadLetterActivities.class, withSettings().withoutAnnotations());
        wf.registerActivitiesImplementations(refunds, deadLetters);
        env.newWorker(TaskQueues.PSP_POLLING).registerActivitiesImplementations(psp);
        env.newWorker(TaskQueues.NOTIFICATIONS).registerActivitiesImplementations(notifications);
        env.start();
        when(refunds.finalizeRefund(anyString(), any(), any())).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void sendsRefundRecordsReferencePollsUntilSucceededThenNotifies() {
        when(psp.createRefund(eq("psp_pay"), anyString(), eq(AMOUNT), eq("EUR"))).thenReturn(refund(PspRefundStatus.PENDING));
        when(psp.fetchRefund("re_1")).thenReturn(refund(PspRefundStatus.PENDING), refund(PspRefundStatus.SUCCEEDED));

        String id = run();

        var order = inOrder(psp, refunds, notifications);
        order.verify(psp).createRefund("psp_pay", id, AMOUNT, "EUR"); // refund id = provider idempotency key
        order.verify(refunds).recordRefundPspReference(id, "re_1");
        order.verify(psp, times(2)).fetchRefund("re_1");
        order.verify(refunds).finalizeRefund(id, RefundStatus.SUCCEEDED, null);
        verify(notifications).sendRefundEmail(id);
        verify(notifications).notifyMerchantOfRefund(id);
        verify(notifications, never()).notifyMerchant(anyString()); // not the payment's event
    }

    @Test
    void providerFailureMakesItFailedWithTheReason() {
        when(psp.createRefund(anyString(), anyString(), any(), anyString())).thenReturn(refund(PspRefundStatus.PENDING));
        when(psp.fetchRefund("re_1")).thenReturn(new PspRefundResponse("re_1", "psp_pay", AMOUNT, "EUR",
                PspRefundStatus.FAILED, "refund_declined"));

        String id = run();

        verify(refunds).finalizeRefund(id, RefundStatus.FAILED, "refund_declined");
        verify(notifications).notifyMerchantOfRefund(id);
    }

    @Test
    void refusalByTheProviderFailsWithoutPolling() {
        when(psp.createRefund(anyString(), anyString(), any(), anyString()))
                .thenThrow(ApplicationFailure.newNonRetryableFailure("amount_exceeds_refundable", PspActivitiesImpl.REJECTED));

        String id = run();

        verify(psp, never()).fetchRefund(anyString());
        verify(refunds, never()).recordRefundPspReference(anyString(), anyString());
        verify(refunds).finalizeRefund(id, RefundStatus.FAILED, "Rejected by provider: amount_exceeds_refundable");
    }

    @Test
    void keepsSendingThroughAProviderOutageInsteadOfGivingUp() {
        when(psp.createRefund(anyString(), anyString(), any(), anyString()))
                .thenThrow(new RuntimeException("503"), new RuntimeException("503"), new RuntimeException("503"))
                .thenReturn(refund(PspRefundStatus.SUCCEEDED)); // settled at once: no poll needed

        String id = run();

        verify(psp, times(4)).createRefund(anyString(), anyString(), any(), anyString());
        verify(psp, never()).fetchRefund(anyString());
        verify(refunds).finalizeRefund(id, RefundStatus.SUCCEEDED, null);
    }

    @Test
    void waitsAsLongAsTheProviderNeedsWithNoDeadline() {
        when(psp.createRefund(anyString(), anyString(), any(), anyString())).thenReturn(refund(PspRefundStatus.PENDING));
        // 30 checks: past the 5-minute payment timeout in CFG, which refunds deliberately don't have
        var answers = new PspRefundResponse[30];
        java.util.Arrays.fill(answers, refund(PspRefundStatus.PENDING));
        answers[29] = refund(PspRefundStatus.SUCCEEDED);
        when(psp.fetchRefund("re_1")).thenThrow(ApplicationFailure.newNonRetryableFailure("down", "Outage"))
                .thenReturn(refund(PspRefundStatus.PENDING), answers);

        long start = env.currentTimeMillis();
        String id = run();

        assertThat(env.currentTimeMillis() - start).isGreaterThan(CFG.timeoutMs());
        verify(refunds).finalizeRefund(id, RefundStatus.SUCCEEDED, null);
    }

    @Test
    void notificationThatGivesUpIsDeadLetteredWithTheRefund() {
        when(psp.createRefund(anyString(), anyString(), any(), anyString())).thenReturn(refund(PspRefundStatus.SUCCEEDED));
        doThrow(new RuntimeException("merchant 503")).when(notifications).notifyMerchantOfRefund(anyString());

        String id = run();

        verify(deadLetters).recordRefundDeadLetter(eq("pay-1"), eq(id), eq(NotificationChannel.MERCHANT_WEBHOOK), contains("merchant 503"));
        verify(notifications).sendRefundEmail(id); // the email went out regardless
    }

    @Test
    void noNotificationsWhenSomeoneElseFinalizedIt() {
        when(psp.createRefund(anyString(), anyString(), any(), anyString())).thenReturn(refund(PspRefundStatus.SUCCEEDED));
        when(refunds.finalizeRefund(anyString(), any(), any())).thenReturn(false);

        run();

        verifyNoInteractions(notifications);
    }

    private String run() {
        String refundId = UUID.randomUUID().toString();
        env.getWorkflowClient().newWorkflowStub(RefundWorkflow.class, WorkflowOptions.newBuilder()
                        .setWorkflowId(RefundWorkflow.workflowId(refundId))
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS).build())
                .refund(RefundInput.start(refundId, "pay-1", "psp_pay", AMOUNT, "EUR", CFG, NOTIFY));
        return refundId;
    }

    private static PspRefundResponse refund(PspRefundStatus status) {
        return new PspRefundResponse("re_1", "psp_pay", AMOUNT, "EUR", status, null);
    }
}
