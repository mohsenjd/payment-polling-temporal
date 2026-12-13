package com.example.paymentpolling.workflow;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/** Tells the customer and the merchant about one chargeback, with the usual retries and dead letters. */
@WorkflowInterface
public interface ChargebackWorkflow {

    record Input(String chargebackId, String paymentId, NotificationPolicy notifications) {
    }

    static String workflowId(String chargebackId) {
        return "chargeback-" + chargebackId;
    }

    @WorkflowMethod
    void notifyChargeback(Input input);
}
