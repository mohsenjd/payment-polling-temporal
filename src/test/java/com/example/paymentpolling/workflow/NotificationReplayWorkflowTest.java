package com.example.paymentpolling.workflow;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.workflow.NotificationReplayWorkflow.ReplayInput;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class NotificationReplayWorkflowTest {

    private static final NotificationPolicy POLICY = new NotificationPolicy(Duration.ofHours(1).toMillis(),
            Duration.ofMinutes(5).toMillis());

    private TestWorkflowEnvironment env;
    private NotificationActivities notifications;
    private DeadLetterActivities deadLetters;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        var wf = env.newWorker(TaskQueues.PAYMENT_WORKFLOWS);
        wf.registerWorkflowImplementationTypes(NotificationReplayWorkflowImpl.class);
        deadLetters = mock(DeadLetterActivities.class, withSettings().withoutAnnotations());
        wf.registerActivitiesImplementations(deadLetters);
        notifications = mock(NotificationActivities.class, withSettings().withoutAnnotations());
        env.newWorker(TaskQueues.NOTIFICATIONS).registerActivitiesImplementations(notifications);
        env.start();
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void deliveredReplayClosesDeadLetter() {
        doThrow(new RuntimeException("still down")).doNothing().when(notifications).notifyMerchant("p1");

        replay("dl1", "p1", NotificationChannel.MERCHANT_WEBHOOK);

        verify(notifications, times(2)).notifyMerchant("p1");
        verify(deadLetters).markReplayed("dl1");
        verify(deadLetters, never()).markReplayFailed(anyString(), anyString());
    }

    @Test
    void replayOfEmailUsesEmailChannel() {
        replay("dl2", "p2", NotificationChannel.CUSTOMER_EMAIL);

        verify(notifications).sendCustomerEmail("p2");
        verify(notifications, never()).notifyMerchant(anyString());
        verify(deadLetters).markReplayed("dl2");
    }

    @Test
    void replayThatGivesUpAgainKeepsDeadLetterOpen() {
        doThrow(new RuntimeException("merchant 503")).when(notifications).notifyMerchant("p3");

        replay("dl3", "p3", NotificationChannel.MERCHANT_WEBHOOK); // retries for the 1h window (skipped)

        verify(deadLetters).markReplayFailed(eq("dl3"), contains("merchant 503"));
        verify(deadLetters, never()).markReplayed(anyString());
    }

    @Test
    void replayOfARefundNotificationResendsTheRefundsNotThePayments() {
        env.getWorkflowClient().newWorkflowStub(NotificationReplayWorkflow.class,
                        WorkflowOptions.newBuilder().setWorkflowId(NotificationReplayWorkflow.workflowId("dl4"))
                                .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS).build())
                .replay(new ReplayInput("dl4", "p4", NotificationChannel.MERCHANT_WEBHOOK, POLICY, "r4"));

        verify(notifications).notifyMerchantOfRefund("r4");
        verify(notifications, never()).notifyMerchant(anyString());
        verify(deadLetters).markReplayed("dl4");
    }

    @Test
    void replayOfAChargebackNotificationResendsTheChargebacks() {
        env.getWorkflowClient().newWorkflowStub(NotificationReplayWorkflow.class,
                        WorkflowOptions.newBuilder().setWorkflowId(NotificationReplayWorkflow.workflowId("dl5"))
                                .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS).build())
                .replay(new ReplayInput("dl5", "p5", NotificationChannel.CUSTOMER_EMAIL, POLICY, null, "c5"));

        verify(notifications).sendChargebackEmail("c5");
        verify(notifications, never()).sendCustomerEmail(anyString());
        verify(deadLetters).markReplayed("dl5");
    }

    private void replay(String deadLetterId, String paymentId, NotificationChannel channel) {
        env.getWorkflowClient().newWorkflowStub(NotificationReplayWorkflow.class,
                        WorkflowOptions.newBuilder()
                                .setWorkflowId(NotificationReplayWorkflow.workflowId(deadLetterId))
                                .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS).build())
                .replay(new ReplayInput(deadLetterId, paymentId, channel, POLICY));
    }
}
