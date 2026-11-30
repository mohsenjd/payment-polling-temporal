package com.example.paymentpolling.workflow;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/** One instance per payment: poll the provider until final, record it, notify customer and merchant. */
@WorkflowInterface
public interface PaymentTrackingWorkflow {

    @WorkflowMethod
    void track(TrackPaymentInput input);

    /** Skip the current wait and poll immediately. */
    @SignalMethod
    void checkNow();

    @QueryMethod
    TrackingProgress progress();
}
