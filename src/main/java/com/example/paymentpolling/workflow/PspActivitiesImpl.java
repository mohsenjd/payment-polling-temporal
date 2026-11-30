package com.example.paymentpolling.workflow;

import com.example.paymentpolling.psp.PspClient;
import com.example.paymentpolling.psp.PspPaymentResponse;
import io.temporal.failure.ApplicationFailure;
import io.temporal.spring.boot.ActivityImpl;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

@Component
@ActivityImpl(taskQueues = TaskQueues.PSP_POLLING)
public class PspActivitiesImpl implements PspActivities {

    public static final String UNKNOWN_PAYMENT = "UnknownPspPayment";

    private final PspClient psp;

    public PspActivitiesImpl(PspClient psp) {
        this.psp = psp;
    }

    @Override
    public PspPaymentResponse fetchStatus(String pspReference) {
        try {
            return psp.getPayment(pspReference);
        } catch (HttpClientErrorException.NotFound e) {
            // Retrying won't help; let the workflow decide what to do.
            throw ApplicationFailure.newNonRetryableFailure("Provider does not know " + pspReference, UNKNOWN_PAYMENT);
        }
        // Everything else (5xx, 429, timeouts) propagates and is retried per the workflow's RetryOptions.
    }
}
