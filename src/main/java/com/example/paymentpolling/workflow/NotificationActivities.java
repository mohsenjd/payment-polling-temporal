package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface NotificationActivities {
    void sendCustomerEmail(String paymentId);

    void notifyMerchant(String paymentId);
}
