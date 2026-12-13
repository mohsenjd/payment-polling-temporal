package com.example.paymentpolling.workflow;

import com.example.paymentpolling.deadletter.NotificationChannel;
import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface DeadLetterActivities {
    /** Records (or refreshes) the open dead letter for this payment and channel. Idempotent. Returns its id. */
    String recordDeadLetter(String paymentId, NotificationChannel channel, String error);

    /** Same, for a notification about a refund of the payment. */
    String recordRefundDeadLetter(String paymentId, String refundId, NotificationChannel channel, String error);

    /** Same, for a notification about a chargeback of the payment. */
    String recordChargebackDeadLetter(String paymentId, String chargebackId, NotificationChannel channel, String error);

    void markReplayed(String deadLetterId);

    void markReplayFailed(String deadLetterId, String error);
}
