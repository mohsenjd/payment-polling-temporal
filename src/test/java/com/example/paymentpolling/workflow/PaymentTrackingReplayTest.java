package com.example.paymentpolling.workflow;

import io.temporal.testing.WorkflowReplayer;
import java.io.File;
import java.net.URISyntaxException;
import org.junit.jupiter.api.Test;

/**
 * Replays histories recorded by earlier versions of the workflow code against the current code. A change that
 * would break workflows already running in production (a non-determinism error on replay) fails here.
 *
 * <p>Add a history whenever workflow logic changes: run the old code once with the case in question and save
 * {@code WorkflowClient.fetchHistory(id).toJson(true)} under {@code src/test/resources/histories}.
 */
class PaymentTrackingReplayTest {

    /** Old code polled 4 "unknown reference" answers, then the provider answered SUCCEEDED. */
    @Test
    void workflowsThatKeptPollingAnUnknownReferenceStillReplay() throws Exception {
        WorkflowReplayer.replayWorkflowExecution(history("payment-unknown-reference-before-stop.json"),
                PaymentTrackingWorkflowImpl.class);
    }

    private static File history(String name) throws URISyntaxException {
        return new File(PaymentTrackingReplayTest.class.getResource("/histories/" + name).toURI());
    }
}
