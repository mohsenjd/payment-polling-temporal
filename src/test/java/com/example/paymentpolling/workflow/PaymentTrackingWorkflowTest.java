package com.example.paymentpolling.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.psp.PspPaymentResponse;
import com.example.paymentpolling.psp.PspStatus;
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

/**
 * Runs the real workflow code against an in-memory Temporal with time skipping:
 * minutes of polling timers complete in milliseconds. Activities are mocks.
 */
class PaymentTrackingWorkflowTest {

    private static final PollingConfig FAST = new PollingConfig(
            Duration.ofSeconds(2).toMillis(), 2.0, Duration.ofSeconds(30).toMillis(),
            Duration.ofMinutes(5).toMillis(), 1000);

    private static final BigDecimal AMOUNT = new BigDecimal("25.00");

    private TestWorkflowEnvironment env;
    private PspActivities psp;
    private PaymentActivities payments;
    private NotificationActivities notifications;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        Worker wf = env.newWorker(TaskQueues.PAYMENT_WORKFLOWS);
        wf.registerWorkflowImplementationTypes(PaymentTrackingWorkflowImpl.class);

        psp = mock(PspActivities.class, withSettings().withoutAnnotations());
        payments = mock(PaymentActivities.class, withSettings().withoutAnnotations());
        notifications = mock(NotificationActivities.class, withSettings().withoutAnnotations());

        wf.registerActivitiesImplementations(payments);
        env.newWorker(TaskQueues.PSP_POLLING).registerActivitiesImplementations(psp);
        env.newWorker(TaskQueues.NOTIFICATIONS).registerActivitiesImplementations(notifications);
        env.start();
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void pollsUntilSucceededThenFinalizesAndNotifiesOnce() {
        when(psp.fetchStatus("psp_1")).thenReturn(
                status(PspStatus.PROCESSING), status(PspStatus.REQUIRES_ACTION), status(PspStatus.SUCCEEDED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = run("psp_1");

        verify(psp, times(3)).fetchStatus("psp_1");
        verify(payments).finalizePayment(id, PaymentStatus.SUCCEEDED, null);
        verify(notifications).sendCustomerEmail(id);
        verify(notifications).notifyMerchant(id);
    }

    @Test
    void declinedBecomesFailedWithReason() {
        when(psp.fetchStatus("psp_2")).thenReturn(declined());
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = run("psp_2");

        verify(payments).finalizePayment(id, PaymentStatus.FAILED, "insufficient_funds");
        verify(notifications).notifyMerchant(id);
    }

    @Test
    void expiresWhenProviderNeverSettles() {
        when(psp.fetchStatus("psp_3")).thenReturn(status(PspStatus.PROCESSING));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        long start = env.currentTimeMillis();
        String id = run("psp_3");

        assertThat(env.currentTimeMillis() - start).isGreaterThanOrEqualTo(FAST.timeoutMs());
        verify(payments).finalizePayment(eq(id), eq(PaymentStatus.EXPIRED), anyString());
        // 2s,4s,8s,16s then capped at 30s within a 5 minute window -> a bounded number of polls
        verify(psp, atMost(15)).fetchStatus("psp_3");
        verify(notifications).notifyMerchant(id);
    }

    @Test
    void providerOutageDoesNotFailTheWorkflow() {
        when(psp.fetchStatus("psp_4"))
                .thenThrow(new RuntimeException("503 from provider"))  // retried inside the activity
                .thenThrow(ApplicationFailure.newNonRetryableFailure("down", "Outage")) // poll gives up
                .thenReturn(status(PspStatus.SUCCEEDED));               // next scheduled poll works
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = run("psp_4");

        verify(payments).finalizePayment(id, PaymentStatus.SUCCEEDED, null);
    }

    @Test
    void noNotificationsWhenAlreadyFinalizedElsewhere() {
        when(psp.fetchStatus("psp_5")).thenReturn(status(PspStatus.SUCCEEDED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(false);

        run("psp_5");

        verifyNoInteractions(notifications);
    }

    @Test
    void merchantOutageDoesNotBlockEmailOrFailWorkflow() {
        when(psp.fetchStatus("psp_6")).thenReturn(status(PspStatus.SUCCEEDED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);
        doThrow(new RuntimeException("merchant 500")).when(notifications).notifyMerchant(anyString());

        String id = run("psp_6"); // retries for the full schedule-to-close (1 day, skipped), then gives up

        verify(notifications).sendCustomerEmail(id);
        verify(notifications, atLeast(2)).notifyMerchant(id);
    }

    // --- submission step (first run, no provider reference yet) ---

    @Test
    void submitsToProviderRecordsReferenceThenPolls() {
        when(psp.createPayment(anyString(), any(), anyString())).thenReturn("psp_new");
        when(psp.fetchStatus("psp_new")).thenReturn(status(PspStatus.PROCESSING), status(PspStatus.SUCCEEDED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = runFresh();

        var order = inOrder(psp, payments);
        order.verify(psp).createPayment(id, AMOUNT, "EUR");
        order.verify(payments).recordPspReference(id, "psp_new");
        order.verify(psp, times(2)).fetchStatus("psp_new");
        order.verify(payments).finalizePayment(id, PaymentStatus.SUCCEEDED, null);
    }

    @Test
    void transientSubmitErrorsAreRetried() {
        when(psp.createPayment(anyString(), any(), anyString()))
                .thenThrow(new RuntimeException("503"))
                .thenThrow(new RuntimeException("503"))
                .thenReturn("psp_retry");
        when(psp.fetchStatus("psp_retry")).thenReturn(status(PspStatus.SUCCEEDED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = runFresh();

        verify(psp, times(3)).createPayment(id, AMOUNT, "EUR");
        verify(payments).finalizePayment(id, PaymentStatus.SUCCEEDED, null);
    }

    @Test
    void providerRejectionFailsPaymentWithoutPolling() {
        when(psp.createPayment(anyString(), any(), anyString()))
                .thenThrow(ApplicationFailure.newNonRetryableFailure("amount_too_large", PspActivitiesImpl.REJECTED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = runFresh();

        verify(psp, times(1)).createPayment(id, AMOUNT, "EUR");
        verify(psp, never()).fetchStatus(anyString());
        verify(payments, never()).recordPspReference(anyString(), anyString());
        verify(payments).finalizePayment(id, PaymentStatus.FAILED, "Rejected by provider: amount_too_large");
        verify(notifications).notifyMerchant(id);
    }

    @Test
    void providerUnreachableUntilDeadlineExpiresPayment() {
        when(psp.createPayment(anyString(), any(), anyString())).thenThrow(new RuntimeException("connection refused"));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = runFresh();

        verify(psp, never()).fetchStatus(anyString());
        verify(payments).finalizePayment(id, PaymentStatus.EXPIRED, "Could not submit to provider before deadline");
    }

    private String runFresh() {
        return start(null);
    }

    /** Simulates a run that already has a provider reference (e.g. after continue-as-new). */
    private String run(String pspReference) {
        return start(pspReference);
    }

    private String start(String pspReference) {
        String paymentId = UUID.randomUUID().toString();
        PaymentTrackingWorkflow wf = env.getWorkflowClient().newWorkflowStub(PaymentTrackingWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId("payment-" + paymentId)
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                        .build());
        wf.track(new TrackPaymentInput(paymentId, AMOUNT, "EUR", pspReference, FAST, 0, 0, 0));
        return paymentId;
    }

    private static PspPaymentResponse status(PspStatus s) {
        return new PspPaymentResponse("ref", "client", BigDecimal.TEN, "EUR", s, null);
    }

    private static PspPaymentResponse declined() {
        return new PspPaymentResponse("ref", "client", BigDecimal.TEN, "EUR", PspStatus.DECLINED, "insufficient_funds");
    }
}
