package com.example.paymentpolling.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Real workflow code, in-memory Temporal with time skipping, mocked activities. */
class SettlementWorkflowTest {

    private TestWorkflowEnvironment env;
    private SettlementReportActivities report;
    private SettlementActivities db;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        Worker wf = env.newWorker(TaskQueues.PAYMENT_WORKFLOWS);
        wf.registerWorkflowImplementationTypes(SettlementWorkflowImpl.class);
        report = mock(SettlementReportActivities.class, withSettings().withoutAnnotations());
        db = mock(SettlementActivities.class, withSettings().withoutAnnotations());
        wf.registerActivitiesImplementations(db);
        env.newWorker(TaskQueues.PSP_POLLING).registerActivitiesImplementations(report);
        env.start();
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void fetchesTheDayBeforeAndTheDayPageByPageThenMatchesAndFinishes() {
        when(report.loadPage("2026-12-11", null, 50)).thenReturn(null);
        when(report.loadPage("2026-12-12", null, 50)).thenReturn("c1");
        when(report.loadPage("2026-12-12", "c1", 50)).thenReturn("c2");
        when(report.loadPage("2026-12-12", "c2", 50)).thenReturn(null);
        SettlementResult found = new SettlementResult(7, 4, 1, 2, 2, 0);
        when(db.match(eq("2026-12-12"), anyString())).thenReturn(found);

        SettlementResult result = run("2026-12-12");

        assertThat(result).isEqualTo(found);
        ArgumentCaptor<String> runId = ArgumentCaptor.forClass(String.class);
        var order = inOrder(db, report);
        order.verify(db).startRun(eq("2026-12-12"), runId.capture());
        order.verify(report).loadPage("2026-12-11", null, 50);
        order.verify(report).loadPage("2026-12-12", null, 50);
        order.verify(report).loadPage("2026-12-12", "c1", 50);
        order.verify(report).loadPage("2026-12-12", "c2", 50);
        order.verify(db).match("2026-12-12", runId.getValue());
        order.verify(db).finishRun("2026-12-12", runId.getValue(), found);
        order.verify(db).notifyChargebacks(); // after the run is recorded
    }

    @Test
    void aProviderOutageIsWaitedOutNotGivenUpOn() {
        when(report.loadPage(anyString(), isNull(), eq(50)))
                .thenThrow(new RuntimeException("503"), new RuntimeException("503"), new RuntimeException("503"))
                .thenReturn(null);
        when(db.match(anyString(), anyString())).thenReturn(new SettlementResult(0, 0, 0, 0, 0, 0));

        run("2026-12-12");

        verify(report, times(5)).loadPage(anyString(), isNull(), eq(50)); // 3 failures, then both days
        verify(db).finishRun(eq("2026-12-12"), anyString(), any());
    }

    @Test
    void eachRunHasItsOwnId() {
        when(report.loadPage(anyString(), isNull(), eq(50))).thenReturn(null);
        when(db.match(anyString(), anyString())).thenReturn(new SettlementResult(0, 0, 0, 0, 0, 0));

        run("2026-12-12");
        run("2026-12-12"); // a re-run

        ArgumentCaptor<String> ids = ArgumentCaptor.forClass(String.class);
        verify(db, times(2)).startRun(eq("2026-12-12"), ids.capture());
        assertThat(ids.getAllValues()).doesNotHaveDuplicates(); // so the re-run can tell what it no longer finds
    }

    private SettlementResult run(String date) {
        SettlementWorkflow wf = env.getWorkflowClient().newWorkflowStub(SettlementWorkflow.class, WorkflowOptions.newBuilder()
                .setWorkflowId(SettlementWorkflow.workflowId(date))
                .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                .build());
        return WorkflowClient.execute(wf::reconcile, new SettlementWorkflow.Input(date, 50)).join();
    }
}
