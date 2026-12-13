package com.example.paymentpolling.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import com.example.paymentpolling.psp.PspPaymentResponse;
import com.example.paymentpolling.psp.PspStatus;
import com.example.paymentpolling.reconciliation.ReconciliationStatus;
import com.example.paymentpolling.refund.RefundStatus;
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

/** Real workflow code, in-memory Temporal with time skipping (an hour-long window passes instantly), mocked activities. */
class ReconciliationWorkflowTest {

    private static final ReconciliationConfig CONFIG = new ReconciliationConfig(
            Duration.ofMinutes(1).toMillis(), 2.0, Duration.ofMinutes(10).toMillis(), Duration.ofHours(1).toMillis());
    private static final NotificationPolicy NOTIFY = new NotificationPolicy(Duration.ofDays(1).toMillis(),
            Duration.ofMinutes(10).toMillis());

    private TestWorkflowEnvironment env;
    private PspActivities psp;
    private ReconciliationActivities db;
    private NotificationActivities notifications;
    private String paymentId;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        Worker wf = env.newWorker(TaskQueues.PAYMENT_WORKFLOWS);
        wf.registerWorkflowImplementationTypes(ReconciliationWorkflowImpl.class);
        psp = mock(PspActivities.class, withSettings().withoutAnnotations());
        db = mock(ReconciliationActivities.class, withSettings().withoutAnnotations());
        notifications = mock(NotificationActivities.class, withSettings().withoutAnnotations());
        wf.registerActivitiesImplementations(db, mock(DeadLetterActivities.class, withSettings().withoutAnnotations()));
        env.newWorker(TaskQueues.PSP_POLLING).registerActivitiesImplementations(psp);
        env.newWorker(TaskQueues.NOTIFICATIONS).registerActivitiesImplementations(notifications);
        env.start();
        paymentId = UUID.randomUUID().toString();
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void declinedAfterExpiryIsClosedWithoutAPerson() {
        when(psp.fetchStatus("psp_1")).thenReturn(status(PspStatus.PROCESSING), status(PspStatus.DECLINED));

        run("psp_1");

        verify(db).recordOutcome(eq(paymentId), eq(ReconciliationStatus.CONFIRMED_UNPAID), eq("DECLINED"), eq("psp_1"),
                contains("no money moved"));
        verify(db, never()).acceptLateSuccess(anyString());
        verifyNoInteractions(notifications);
    }

    @Test
    void neverSubmittedPaymentIsLookedUpThenClosedAsNotAtProvider() {
        when(psp.findByClientReference(paymentId)).thenReturn(null);

        run(null);

        verify(psp, atLeast(5)).findByClientReference(paymentId); // kept looking for the whole window
        verify(psp, never()).fetchStatus(anyString());
        verify(db).recordOutcome(eq(paymentId), eq(ReconciliationStatus.NOT_AT_PROVIDER), eq("NOT_FOUND"), isNull(), anyString());
    }

    @Test
    void lateSuccessWaitsForOpsThenAcceptMarksSucceededAndNotifies() {
        // Expired before the create response arrived: found by lookup, then settles on a later check.
        when(psp.findByClientReference(paymentId)).thenReturn(status(PspStatus.PROCESSING));
        when(psp.fetchStatus("psp_1")).thenReturn(status(PspStatus.SUCCEEDED));
        when(db.acceptLateSuccess(paymentId)).thenReturn(true);

        WorkflowStub stub = start(null);
        awaitPhase(stub, "NEEDS_ACTION");
        verify(db).recordOutcome(eq(paymentId), eq(ReconciliationStatus.NEEDS_ACTION), eq("SUCCEEDED"), eq("psp_1"), anyString());
        verify(db, never()).acceptLateSuccess(anyString()); // nothing changes without a person

        env.sleep(Duration.ofDays(3)); // still waiting days later
        assertThat(stub.query("phase", String.class)).isEqualTo("NEEDS_ACTION");

        stub.signal("accept");
        stub.getResult(Void.class);

        verify(db).acceptLateSuccess(paymentId);
        verify(notifications).sendCustomerEmail(paymentId);
        verify(notifications).notifyMerchant(paymentId);
        verify(db, never()).resolve(anyString(), anyString());
    }

    @Test
    void stillUnresolvedAtProviderCannotBeAcceptedOnlyResolved() {
        when(psp.fetchStatus("psp_1")).thenReturn(status(PspStatus.PROCESSING));

        WorkflowStub stub = start("psp_1");
        awaitPhase(stub, "NEEDS_ACTION");
        verify(db).recordOutcome(eq(paymentId), eq(ReconciliationStatus.NEEDS_ACTION), eq("PROCESSING"), eq("psp_1"),
                contains("Still no final status"));

        stub.signal("accept"); // ignored: the provider never confirmed the money
        stub.signal("resolve", "cancelled at provider");
        stub.getResult(Void.class);

        verify(db, never()).acceptLateSuccess(anyString());
        verify(db).resolve(paymentId, "cancelled at provider");
        verifyNoInteractions(notifications);
    }

    @Test
    void referenceTheProviderNoLongerKnowsNeedsAPersonAndSaysSo() {
        when(psp.fetchStatus("psp_1")).thenThrow(
                ApplicationFailure.newNonRetryableFailure("Provider does not know psp_1", PspActivitiesImpl.UNKNOWN_PAYMENT));

        WorkflowStub stub = start("psp_1");
        awaitPhase(stub, "NEEDS_ACTION");

        verify(db).recordOutcome(eq(paymentId), eq(ReconciliationStatus.NEEDS_ACTION), eq("UNKNOWN_REFERENCE"), eq("psp_1"),
                contains("does not recognise reference psp_1"));
        stub.signal("resolve", "provider confirmed it was never charged");
        stub.getResult(Void.class);
    }

    @Test
    void acceptedByAnotherWaySendsNoNotifications() {
        when(psp.fetchStatus("psp_1")).thenReturn(status(PspStatus.SUCCEEDED));
        when(db.acceptLateSuccess(paymentId)).thenReturn(false); // payment was no longer EXPIRED

        WorkflowStub stub = start("psp_1");
        awaitPhase(stub, "NEEDS_ACTION");
        stub.signal("accept");
        stub.getResult(Void.class);

        verifyNoInteractions(notifications);
    }

    @Test
    void refundDecisionWaitsForTheRefundToSettleThenClosesAsRefunded() {
        when(psp.fetchStatus("psp_1")).thenReturn(status(PspStatus.SUCCEEDED));
        when(db.checkRefund("r1")).thenReturn(new RefundCheck(RefundStatus.PENDING, null), new RefundCheck(RefundStatus.PENDING, null),
                new RefundCheck(RefundStatus.SUCCEEDED, null));

        WorkflowStub stub = start("psp_1");
        awaitPhase(stub, "NEEDS_ACTION");
        stub.signal("refund", "r1", "customer asked for the money back");
        stub.signal("refund", "r1", "customer asked for the money back"); // a retried request: ignored
        stub.signal("accept");                                             // too late: a refund is under way
        stub.getResult(Void.class);

        var order = inOrder(db);
        order.verify(db).startRefunding(paymentId, "r1");
        order.verify(db, times(3)).checkRefund("r1");
        order.verify(db).finishRefunding(paymentId, "Refunded (refund r1): customer asked for the money back");
        verify(db, never()).acceptLateSuccess(anyString());
        verify(db, never()).refundFailed(anyString(), anyString());
        verifyNoInteractions(notifications); // the refund's own workflow tells customer and merchant
    }

    @Test
    void failedRefundNeedsADecisionAgainAndASecondRefundCanFollow() {
        when(psp.fetchStatus("psp_1")).thenReturn(status(PspStatus.SUCCEEDED));
        when(db.checkRefund("r1")).thenReturn(new RefundCheck(RefundStatus.FAILED, "card closed"));
        when(db.checkRefund("r2")).thenReturn(new RefundCheck(RefundStatus.SUCCEEDED, null));

        WorkflowStub stub = start("psp_1");
        awaitPhase(stub, "NEEDS_ACTION");
        stub.signal("refund", "r1", null);
        verifyEventually(() -> verify(db).refundFailed(eq(paymentId), contains("Refund r1 failed (card closed)")));
        assertThat(stub.query("phase", String.class)).isEqualTo("NEEDS_ACTION");

        stub.signal("refund", "r1", null); // a late retry of the failed attempt: ignored
        stub.signal("refund", "r2", null);
        stub.getResult(Void.class);

        verify(db, times(1)).startRefunding(paymentId, "r1");
        verify(db).startRefunding(paymentId, "r2");
        verify(db).finishRefunding(paymentId, "Refunded (refund r2)");
    }

    @Test
    void refundIsOnlyForALateSuccess() {
        when(psp.fetchStatus("psp_1")).thenReturn(status(PspStatus.PROCESSING));

        WorkflowStub stub = start("psp_1");
        awaitPhase(stub, "NEEDS_ACTION");
        stub.signal("refund", "r1", null); // ignored: the provider never confirmed the money
        stub.signal("resolve", "cancelled at provider");
        stub.getResult(Void.class);

        verify(db, never()).startRefunding(anyString(), anyString());
        verify(db).resolve(paymentId, "cancelled at provider");
    }

    @Test
    void providerOutageDuringCheckDoesNotFailTheWorkflow() {
        when(psp.fetchStatus("psp_1"))
                .thenThrow(new RuntimeException("503"))
                .thenReturn(status(PspStatus.DECLINED));

        run("psp_1");

        verify(db).recordOutcome(eq(paymentId), eq(ReconciliationStatus.CONFIRMED_UNPAID), any(), any(), any());
    }

    private void run(String pspReference) {
        start(pspReference).getResult(Void.class);
    }

    private WorkflowStub start(String pspReference) {
        ReconciliationWorkflow wf = env.getWorkflowClient().newWorkflowStub(ReconciliationWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId(ReconciliationWorkflow.workflowId(paymentId))
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                        .build());
        WorkflowClient.start(wf::reconcile, new ReconciliationWorkflow.Input(paymentId, pspReference, CONFIG, NOTIFY));
        return WorkflowStub.fromTyped(wf);
    }

    /** Skips time in steps until the workflow reports the phase (time only moves when we sleep here). */
    private void awaitPhase(WorkflowStub stub, String phase) {
        for (int i = 0; i < 100 && !phase.equals(stub.query("phase", String.class)); i++) {
            env.sleep(Duration.ofMinutes(5));
        }
        assertThat(stub.query("phase", String.class)).isEqualTo(phase);
    }

    /** Lets the workflow run (skipping time) until the check passes. */
    private void verifyEventually(Runnable check) {
        AssertionError last = null;
        for (int i = 0; i < 100; i++) {
            try {
                check.run();
                return;
            } catch (AssertionError e) {
                last = e;
                env.sleep(Duration.ofSeconds(5));
            }
        }
        throw last;
    }

    private static PspPaymentResponse status(PspStatus s) {
        return new PspPaymentResponse("psp_1", null, new BigDecimal("25.00"), "EUR", s,
                s == PspStatus.DECLINED ? "insufficient_funds" : null);
    }
}
