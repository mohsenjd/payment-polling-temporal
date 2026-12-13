package com.example.paymentpolling.workflow;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * One instance per EXPIRED payment: finds out what the provider really did with it. A decline or a payment
 * the provider never had is closed automatically. A late success (money moved after we told everyone we
 * could not confirm it), or no final status even now, waits for a person to {@link #accept}, {@link #refund} or
 * {@link #resolve}.
 */
@WorkflowInterface
public interface ReconciliationWorkflow {

    /** @param pspReference null if the payment expired before the provider's create response reached us */
    record Input(String paymentId, String pspReference, ReconciliationConfig config, NotificationPolicy notifications) {
    }

    static String workflowId(String paymentId) {
        return "reconcile-" + paymentId;
    }

    @WorkflowMethod
    void reconcile(Input input);

    /** Ops: the provider settled it, keep the sale. Marks the payment SUCCEEDED and notifies. Only after a late success. */
    @SignalMethod
    void accept();

    /** Ops: handled another way (e.g. refunded or cancelled at the provider). */
    @SignalMethod
    void resolve(String note);

    /**
     * Ops: give the money back. The refund (already saved, its own workflow started) is watched until it settles: then
     * the case is REFUNDED; if it fails, the case needs a decision again. Only after a late success.
     */
    @SignalMethod
    void refund(String refundId, String note);

    /** CHECKING, NEEDS_ACTION, ACCEPTING, REFUNDING, or the final status. */
    @QueryMethod
    String phase();
}
