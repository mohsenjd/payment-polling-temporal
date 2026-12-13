package com.example.paymentpolling.workflow;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * One run per UTC day ({@code settlement-<date>}): fetch the provider's settlement report and check it against our
 * payments and refunds. Re-runnable: lines are upserted, discrepancies are kept per (day, kind, line), and those a
 * re-run no longer finds are cleared.
 */
@WorkflowInterface
public interface SettlementWorkflow {

    /** @param date ISO date (UTC day) to reconcile */
    record Input(String date, int pageSize) {
    }

    static String workflowId(String date) {
        return "settlement-" + date;
    }

    @WorkflowMethod
    SettlementResult reconcile(Input input);

    /** STARTING, FETCHING &lt;date&gt;, MATCHING, DONE. */
    @QueryMethod
    String phase();
}
