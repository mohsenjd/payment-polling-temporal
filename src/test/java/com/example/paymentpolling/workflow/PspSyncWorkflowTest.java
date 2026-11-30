package com.example.paymentpolling.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PspSyncWorkflowTest {

    private static final long T0 = 1_000_000_000L;
    private static final long OVERLAP = 30_000;

    private TestWorkflowEnvironment env;
    private PspSyncActivities activities;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        env.newWorker(TaskQueues.PAYMENT_WORKFLOWS).registerWorkflowImplementationTypes(PspSyncWorkflowImpl.class);
        activities = mock(PspSyncActivities.class, withSettings().withoutAnnotations());
        env.newWorker(TaskQueues.PSP_POLLING).registerActivitiesImplementations(activities);
        env.start();
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void readsAllPagesThenAdvancesWatermarkWithOverlap() {
        when(activities.syncPage(eq(T0 - OVERLAP), isNull(), anyInt())).thenReturn(new SyncPageResult("c1", T0 + 100, 100, 40));
        when(activities.syncPage(eq(T0 - OVERLAP), eq("c1"), anyInt())).thenReturn(new SyncPageResult(null, T0 + 500, 7, 3));
        // second pass starts from the new watermark minus overlap
        when(activities.syncPage(eq(T0 + 500 - OVERLAP), isNull(), anyInt())).thenReturn(new SyncPageResult(null, 0, 0, 0));

        PspSyncWorkflow wf = start(2);
        env.sleep(Duration.ofSeconds(12));

        verify(activities).syncPage(T0 - OVERLAP, null, 100);
        verify(activities).syncPage(T0 - OVERLAP, "c1", 100);
        verify(activities, atLeastOnce()).syncPage(T0 + 500 - OVERLAP, null, 100);
        SyncStatus s = wf.status();
        assertThat(s.changesSeen()).isEqualTo(107);
        assertThat(s.signalled()).isEqualTo(43);
        assertThat(s.failedPasses()).isZero();
    }

    @Test
    void failedPassKeepsWatermarkSoNothingIsSkipped() {
        when(activities.syncPage(anyLong(), isNull(), anyInt()))
                .thenThrow(ApplicationFailure.newNonRetryableFailure("feed down", "Outage"))
                .thenReturn(new SyncPageResult(null, T0 + 900, 1, 1));

        PspSyncWorkflow wf = start(1000);
        env.sleep(Duration.ofSeconds(12));

        ArgumentCaptor<Long> since = ArgumentCaptor.forClass(Long.class);
        verify(activities, atLeast(3)).syncPage(since.capture(), isNull(), anyInt());
        // pass 1 failed, pass 2 retried from the same place, later passes moved on
        assertThat(since.getAllValues().subList(0, 3)).containsExactly(T0 - OVERLAP, T0 - OVERLAP, T0 + 900 - OVERLAP);
        assertThat(wf.status().failedPasses()).isEqualTo(1);
    }

    @Test
    void continuesAsNewWithWatermarkAndTotals() {
        when(activities.syncPage(anyLong(), isNull(), anyInt()))
                .thenReturn(new SyncPageResult(null, T0 + 1_000, 2, 2))
                .thenReturn(new SyncPageResult(null, T0 + 2_000, 3, 1))
                .thenReturn(new SyncPageResult(null, 0, 0, 0));

        PspSyncWorkflow wf = start(1); // continue-as-new after every pass
        env.sleep(Duration.ofSeconds(20));

        verify(activities).syncPage(T0 + 1_000 - OVERLAP, null, 100); // run 2 started at run 1's watermark
        verify(activities, atLeastOnce()).syncPage(T0 + 2_000 - OVERLAP, null, 100);
        assertThat(wf.status().changesSeen()).isEqualTo(5);
        assertThat(wf.status().passes()).isGreaterThanOrEqualTo(3);
    }

    private PspSyncWorkflow start(int passesBeforeContinueAsNew) {
        PspSyncWorkflow wf = env.getWorkflowClient().newWorkflowStub(PspSyncWorkflow.class,
                WorkflowOptions.newBuilder().setWorkflowId(PspSyncWorkflow.WORKFLOW_ID)
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS).build());
        WorkflowClient.start(wf::run, new SyncInput(T0, 3_000, OVERLAP, 100, passesBeforeContinueAsNew, SyncStatus.empty()));
        return wf;
    }
}
