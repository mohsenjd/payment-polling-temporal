package com.example.paymentpolling.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.psp.PspPaymentResponse;
import com.example.paymentpolling.psp.PspStatus;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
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

    private static final PollingConfig FAST = new PollingConfig(0,
            Duration.ofSeconds(2).toMillis(), 2.0, Duration.ofSeconds(30).toMillis(),
            Duration.ofMinutes(5).toMillis(), 1000, 3);

    private static final BigDecimal AMOUNT = new BigDecimal("25.00");

    private TestWorkflowEnvironment env;
    private PspActivities psp;
    private PaymentActivities payments;
    private NotificationActivities notifications;
    private DeadLetterActivities deadLetters;

    /** Production default: retry notifications for a day before dead-lettering. */
    private static final NotificationPolicy NOTIFY = new NotificationPolicy(Duration.ofDays(1).toMillis(),
            Duration.ofMinutes(10).toMillis());

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        Worker wf = env.newWorker(TaskQueues.PAYMENT_WORKFLOWS);
        wf.registerWorkflowImplementationTypes(PaymentTrackingWorkflowImpl.class);

        psp = mock(PspActivities.class, withSettings().withoutAnnotations());
        payments = mock(PaymentActivities.class, withSettings().withoutAnnotations());
        notifications = mock(NotificationActivities.class, withSettings().withoutAnnotations());

        deadLetters = mock(DeadLetterActivities.class, withSettings().withoutAnnotations());
        wf.registerActivitiesImplementations(payments, deadLetters);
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
    void referenceTheProviderDoesNotKnowStopsPollingEarlyAsExpired() {
        when(psp.fetchStatus("psp_gone")).thenThrow(unknownReference());
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        long start = env.currentTimeMillis();
        String id = run("psp_gone");

        verify(psp, times(3)).fetchStatus("psp_gone"); // the limit, not a poll every few seconds for 5 minutes
        assertThat(env.currentTimeMillis() - start).isLessThan(FAST.timeoutMs());
        verify(payments).finalizePayment(eq(id), eq(PaymentStatus.EXPIRED), contains("does not recognise reference psp_gone"));
        verify(notifications).sendCustomerEmail(id);
        verify(notifications).notifyMerchant(id);
    }

    @Test
    void onlyUnknownRepliesInARowCountAndOutagesDoNotResetThem() {
        when(psp.fetchStatus("psp_flaky"))
                .thenThrow(unknownReference(), unknownReference())          // 2 in a row
                .thenReturn(status(PspStatus.PROCESSING))                   // a real answer resets the count
                .thenThrow(unknownReference())
                .thenThrow(ApplicationFailure.newNonRetryableFailure("down", "Outage")) // neither resets nor counts
                .thenThrow(unknownReference())
                .thenReturn(status(PspStatus.SUCCEEDED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = run("psp_flaky");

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

        String id = run("psp_6"); // retries for the full retry window (1 day, skipped), then gives up

        verify(notifications).sendCustomerEmail(id);
        verify(notifications, atLeast(2)).notifyMerchant(id);
        // parked for replay instead of failing the workflow; the email is not dead-lettered
        verify(deadLetters).recordDeadLetter(eq(id), eq(NotificationChannel.MERCHANT_WEBHOOK), contains("merchant 500"));
        verify(deadLetters, never()).recordDeadLetter(anyString(), eq(NotificationChannel.CUSTOMER_EMAIL), anyString());
    }

    @Test
    void successfulNotificationsCreateNoDeadLetters() {
        when(psp.fetchStatus("psp_7")).thenReturn(status(PspStatus.SUCCEEDED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        run("psp_7");

        verifyNoInteractions(deadLetters);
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

    // --- bulk mode: updates pushed by the changes feed ---

    /** Bulk-mode schedule: first own poll only after 60s. */
    private static final PollingConfig BULK = new PollingConfig(Duration.ofSeconds(60).toMillis(),
            Duration.ofSeconds(60).toMillis(), 2.0, Duration.ofMinutes(5).toMillis(), Duration.ofMinutes(30).toMillis(), 1000, 3);

    @Test
    void pushedFinalUpdateCompletesWithoutAnyPoll() throws Exception {
        when(psp.createPayment(anyString(), any(), anyString())).thenReturn("psp_bulk");
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);
        String id = UUID.randomUUID().toString();
        PaymentTrackingWorkflow wf = stub(id);
        WorkflowClient.start(wf::track, new TrackPaymentInput(id, AMOUNT, "EUR", null, BULK, NOTIFY, 0, 0, 0));

        env.sleep(Duration.ofSeconds(5)); // well before the first fallback poll
        wf.providerUpdate(status(PspStatus.PROCESSING)); // non-final: ignored
        wf.providerUpdate(declined());
        WorkflowStub.fromTyped(wf).getResult(Void.class);

        verify(psp, never()).fetchStatus(anyString());
        verify(payments).finalizePayment(id, PaymentStatus.FAILED, "insufficient_funds");
        verify(notifications).notifyMerchant(id);
    }

    @Test
    void duplicatePushedUpdatesAreHarmless() throws Exception {
        when(psp.createPayment(anyString(), any(), anyString())).thenReturn("psp_dup");
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);
        String id = UUID.randomUUID().toString();
        PaymentTrackingWorkflow wf = stub(id);
        WorkflowClient.start(wf::track, new TrackPaymentInput(id, AMOUNT, "EUR", null, BULK, NOTIFY, 0, 0, 0));

        env.sleep(Duration.ofSeconds(1));
        wf.providerUpdate(status(PspStatus.SUCCEEDED));
        wf.providerUpdate(status(PspStatus.SUCCEEDED)); // overlap re-delivery in the same pass
        WorkflowStub.fromTyped(wf).getResult(Void.class);

        verify(payments, times(1)).finalizePayment(id, PaymentStatus.SUCCEEDED, null);
        verify(notifications, times(1)).notifyMerchant(id);
    }

    @Test
    void fallsBackToOwnPollingWhenFeedStaysSilent() {
        when(psp.createPayment(anyString(), any(), anyString())).thenReturn("psp_quiet");
        when(psp.fetchStatus("psp_quiet")).thenReturn(status(PspStatus.SUCCEEDED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);
        String id = UUID.randomUUID().toString();

        long start = env.currentTimeMillis();
        stub(id).track(new TrackPaymentInput(id, AMOUNT, "EUR", null, BULK, NOTIFY, 0, 0, 0));

        assertThat(env.currentTimeMillis() - start).isGreaterThanOrEqualTo(BULK.firstPollDelayMs());
        verify(psp, times(1)).fetchStatus("psp_quiet");
        verify(payments).finalizePayment(id, PaymentStatus.SUCCEEDED, null);
    }

    // --- cancel ---

    @Test
    void cancelWakesTheWorkflowAndCancelsAtTheProvider() {
        when(psp.createPayment(anyString(), any(), anyString())).thenReturn("psp_c1");
        when(psp.cancelPayment("psp_c1")).thenReturn(status(PspStatus.CANCELED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);
        String id = UUID.randomUUID().toString();
        PaymentTrackingWorkflow wf = stub(id);
        long start = env.currentTimeMillis();
        WorkflowClient.start(wf::track, new TrackPaymentInput(id, AMOUNT, "EUR", null, BULK, NOTIFY, 0, 0, 0));

        env.sleep(Duration.ofSeconds(5)); // waiting for its first poll at 60s
        assertThat(wf.progress().phase()).isEqualTo("POLLING");
        wf.cancel("merchant m_x");
        WorkflowStub.fromTyped(wf).getResult(Void.class);

        assertThat(env.currentTimeMillis() - start).isLessThan(BULK.firstPollDelayMs()); // didn't wait for the timer
        verify(psp, never()).fetchStatus(anyString()); // the cancel's answer is the status
        verify(payments).finalizePayment(id, PaymentStatus.CANCELED, "Canceled at the request of merchant m_x");
        verify(notifications).sendCustomerEmail(id);
        verify(notifications).notifyMerchant(id);
    }

    @Test
    void cancelThatComesTooLateKeepsWhatTheProviderSettled() {
        when(psp.createPayment(anyString(), any(), anyString())).thenReturn("psp_c2");
        when(psp.cancelPayment("psp_c2")).thenReturn(status(PspStatus.SUCCEEDED)); // provider: 409, already succeeded
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);
        String id = UUID.randomUUID().toString();
        PaymentTrackingWorkflow wf = stub(id);
        WorkflowClient.start(wf::track, new TrackPaymentInput(id, AMOUNT, "EUR", null, BULK, NOTIFY, 0, 0, 0));

        env.sleep(Duration.ofSeconds(5));
        wf.cancel("merchant m_x");
        WorkflowStub.fromTyped(wf).getResult(Void.class);

        verify(payments).finalizePayment(id, PaymentStatus.SUCCEEDED, null); // money moved: not CANCELED
    }

    @Test
    void cancelKeepsTryingThroughAProviderOutage() {
        when(psp.createPayment(anyString(), any(), anyString())).thenReturn("psp_c3");
        when(psp.cancelPayment("psp_c3"))
                .thenThrow(ApplicationFailure.newNonRetryableFailure("down", "Outage")) // this attempt gives up
                .thenReturn(status(PspStatus.CANCELED));                                // the next one works
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);
        String id = UUID.randomUUID().toString();
        PaymentTrackingWorkflow wf = stub(id);
        WorkflowClient.start(wf::track, new TrackPaymentInput(id, AMOUNT, "EUR", null, BULK, NOTIFY, 0, 0, 0));

        env.sleep(Duration.ofSeconds(5));
        wf.cancel("ops user ops");
        wf.cancel("merchant m_x"); // a second request changes nothing
        WorkflowStub.fromTyped(wf).getResult(Void.class);

        verify(psp, times(2)).cancelPayment("psp_c3");
        verify(psp, never()).fetchStatus(anyString()); // retried the cancel, not a poll
        verify(payments).finalizePayment(id, PaymentStatus.CANCELED, "Canceled at the request of ops user ops");
    }

    @Test
    void cancelDuringSubmissionIsSentOnceTheProviderHasTheReference() {
        when(psp.createPayment(anyString(), any(), anyString())).thenAnswer(inv -> {
            Thread.sleep(500); // still submitting when the cancel arrives
            return "psp_c4";
        });
        when(psp.cancelPayment("psp_c4")).thenReturn(status(PspStatus.CANCELED));
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);
        String id = UUID.randomUUID().toString();
        PaymentTrackingWorkflow wf = stub(id);
        WorkflowClient.start(wf::track, new TrackPaymentInput(id, AMOUNT, "EUR", null, BULK, NOTIFY, 0, 0, 0));

        wf.cancel("merchant m_x");
        WorkflowStub.fromTyped(wf).getResult(Void.class);

        var order = inOrder(psp, payments);
        order.verify(psp).createPayment(eq(id), any(), eq("EUR"));
        order.verify(psp).cancelPayment("psp_c4");
        order.verify(payments).finalizePayment(id, PaymentStatus.CANCELED, "Canceled at the request of merchant m_x");
    }

    @Test
    void canceledReportedByTheProviderItselfIsCanceled() {
        when(psp.fetchStatus("psp_c5")).thenReturn(status(PspStatus.CANCELED)); // e.g. canceled in its dashboard
        when(payments.finalizePayment(anyString(), any(), any())).thenReturn(true);

        String id = run("psp_c5");

        verify(payments).finalizePayment(id, PaymentStatus.CANCELED, "Canceled at the provider");
    }

    private PaymentTrackingWorkflow stub(String paymentId) {
        return env.getWorkflowClient().newWorkflowStub(PaymentTrackingWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId("payment-" + paymentId)
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                        .build());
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
        wf.track(new TrackPaymentInput(paymentId, AMOUNT, "EUR", pspReference, FAST, NOTIFY, 0, 0, 0));
        return paymentId;
    }

    private static PspPaymentResponse status(PspStatus s) {
        return new PspPaymentResponse("ref", "client", BigDecimal.TEN, "EUR", s, null);
    }

    private static ApplicationFailure unknownReference() {
        return ApplicationFailure.newNonRetryableFailure("Provider does not know it", PspActivitiesImpl.UNKNOWN_PAYMENT);
    }

    private static PspPaymentResponse declined() {
        return new PspPaymentResponse("ref", "client", BigDecimal.TEN, "EUR", PspStatus.DECLINED, "insufficient_funds");
    }
}
