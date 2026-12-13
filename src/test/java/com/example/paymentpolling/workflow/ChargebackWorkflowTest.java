package com.example.paymentpolling.workflow;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.example.paymentpolling.deadletter.NotificationChannel;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real workflow code, in-memory Temporal with time skipping, mocked activities. */
class ChargebackWorkflowTest {

    private static final NotificationPolicy POLICY = new NotificationPolicy(Duration.ofHours(1).toMillis(),
            Duration.ofMinutes(5).toMillis());

    private TestWorkflowEnvironment env;
    private NotificationActivities notifications;
    private DeadLetterActivities deadLetters;
    private ChargebackActivities chargebacks;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        var wf = env.newWorker(TaskQueues.PAYMENT_WORKFLOWS);
        wf.registerWorkflowImplementationTypes(ChargebackWorkflowImpl.class);
        deadLetters = mock(DeadLetterActivities.class, withSettings().withoutAnnotations());
        chargebacks = mock(ChargebackActivities.class, withSettings().withoutAnnotations());
        wf.registerActivitiesImplementations(deadLetters, chargebacks);
        notifications = mock(NotificationActivities.class, withSettings().withoutAnnotations());
        env.newWorker(TaskQueues.NOTIFICATIONS).registerActivitiesImplementations(notifications);
        env.start();
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void tellsCustomerAndMerchantThenMarksItNotified() {
        doThrow(new RuntimeException("merchant 500")).doNothing().when(notifications).notifyMerchantOfChargeback("c1");

        run("c1", "p1");

        verify(notifications).sendChargebackEmail("c1");
        verify(notifications, times(2)).notifyMerchantOfChargeback("c1"); // retried
        verify(deadLetters, never()).recordChargebackDeadLetter(anyString(), anyString(), any(), anyString());
        verify(chargebacks).markNotified("c1");
    }

    @Test
    void aWebhookThatGivesUpIsDeadLetteredWithTheChargebackAndTheRestCarriesOn() {
        doThrow(new RuntimeException("merchant 503")).when(notifications).notifyMerchantOfChargeback("c2");

        run("c2", "p2"); // retries for the 1h window (skipped)

        verify(deadLetters).recordChargebackDeadLetter(eq("p2"), eq("c2"), eq(NotificationChannel.MERCHANT_WEBHOOK),
                contains("merchant 503"));
        verify(notifications).sendChargebackEmail("c2");
        verify(chargebacks).markNotified("c2");
    }

    private void run(String chargebackId, String paymentId) {
        env.getWorkflowClient().newWorkflowStub(ChargebackWorkflow.class, WorkflowOptions.newBuilder()
                        .setWorkflowId(ChargebackWorkflow.workflowId(chargebackId))
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS).build())
                .notifyChargeback(new ChargebackWorkflow.Input(chargebackId, paymentId, POLICY));
    }
}
