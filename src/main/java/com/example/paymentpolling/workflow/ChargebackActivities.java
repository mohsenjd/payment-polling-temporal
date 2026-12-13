package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface ChargebackActivities {

    /** Email and webhook are done with (delivered or dead-lettered). Idempotent. */
    void markNotified(String chargebackId);
}
