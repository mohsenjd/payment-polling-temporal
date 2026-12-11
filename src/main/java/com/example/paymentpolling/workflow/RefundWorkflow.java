package com.example.paymentpolling.workflow;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * One instance per refund: send it to the provider, poll until the provider settles it, record the outcome,
 * tell the customer and the merchant. There is no deadline: nobody is waiting at a checkout, and an unanswered
 * refund must not be guessed at. A refund that stays pending too long raises the RefundTakingLong alert.
 */
@WorkflowInterface
public interface RefundWorkflow {

    static String workflowId(String refundId) {
        return "refund-" + refundId;
    }

    @WorkflowMethod
    void refund(RefundInput input);

    @QueryMethod
    TrackingProgress progress();
}
