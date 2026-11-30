package com.example.paymentpolling.workflow;

import com.example.paymentpolling.psp.PspPaymentResponse;
import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface PspActivities {
    PspPaymentResponse fetchStatus(String pspReference);
}
