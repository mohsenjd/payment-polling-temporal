package com.example.paymentpolling.workflow;

import com.example.paymentpolling.psp.PspPaymentResponse;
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

    /**
     * The provider reported a new status for this payment through the bulk changes feed
     * ({@link PspSyncWorkflow}). A final status completes the payment without another poll.
     */
    /**
     * Cancel the payment if it hasn't settled. The workflow asks the provider (right away, or once the payment has
     * been submitted) and keeps asking through outages; the provider has the final word: CANCELED, or the status it
     * had already settled at. {@code requestedBy} is recorded in the reason. Repeated signals are harmless.
     */
    @SignalMethod
    void cancel(String requestedBy);

    @SignalMethod
    void providerUpdate(PspPaymentResponse update);

    @QueryMethod
    TrackingProgress progress();
}
