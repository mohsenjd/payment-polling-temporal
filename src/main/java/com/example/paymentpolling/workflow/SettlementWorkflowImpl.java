package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.spring.boot.WorkflowImpl;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.time.LocalDate;
import org.slf4j.Logger;

@WorkflowImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class SettlementWorkflowImpl implements SettlementWorkflow {

    private static final Logger log = Workflow.getLogger(SettlementWorkflowImpl.class);

    /**
     * A page is retried until the provider answers, backing off to 5 minutes: the report may not be ready yet, or the
     * provider is down. No deadline: an unreconciled day raises SettlementNotReconciled instead.
     */
    private final SettlementReportActivities report = Workflow.newActivityStub(SettlementReportActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PSP_POLLING) // shares the provider rate limit
                    .setStartToCloseTimeout(Duration.ofSeconds(30))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(1))
                            .setBackoffCoefficient(2.0)
                            .setMaximumInterval(Duration.ofMinutes(5))
                            .build())
                    .build());

    private final SettlementActivities db = Workflow.newActivityStub(SettlementActivities.class,
            ActivityOptions.newBuilder()
                    .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                    .setStartToCloseTimeout(Duration.ofMinutes(2)) // matching a busy day reads many rows
                    .build());

    private String phase = "STARTING";

    @Override
    public SettlementResult reconcile(Input in) {
        String runId = Workflow.randomUUID().toString();
        LocalDate day = LocalDate.parse(in.date());
        db.startRun(in.date(), runId);

        // The day before too: a payment the provider settled just before midnight, that we saw just after, is on
        // that day's report, and must not count as missing from this one.
        for (LocalDate d : new LocalDate[] {day.minusDays(1), day}) {
            phase = "FETCHING " + d;
            String cursor = null;
            do {
                cursor = report.loadPage(d.toString(), cursor, in.pageSize());
            } while (cursor != null);
        }

        phase = "MATCHING";
        SettlementResult result = db.match(in.date(), runId);
        db.finishRun(in.date(), runId, result);
        // After the last step of earlier versions, so runs already in flight replay unchanged.
        phase = "NOTIFYING CHARGEBACKS";
        db.notifyChargebacks();
        phase = "DONE";
        log.info("Settlement {} reconciled: {}", in.date(), result);
        return result;
    }

    @Override
    public String phase() {
        return phase;
    }
}
