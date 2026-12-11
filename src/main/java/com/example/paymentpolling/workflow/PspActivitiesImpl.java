package com.example.paymentpolling.workflow;

import com.example.paymentpolling.psp.PspClient;
import com.example.paymentpolling.psp.PspPaymentResponse;
import com.example.paymentpolling.psp.PspRefundResponse;
import io.temporal.failure.ApplicationFailure;
import io.temporal.spring.boot.ActivityImpl;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

@Component
@ActivityImpl(taskQueues = TaskQueues.PSP_POLLING)
public class PspActivitiesImpl implements PspActivities {

    public static final String UNKNOWN_PAYMENT = "UnknownPspPayment";
    public static final String REJECTED = "PspRejected";

    private final PspClient psp;

    public PspActivitiesImpl(PspClient psp) {
        this.psp = psp;
    }

    @Override
    public String createPayment(String paymentId, BigDecimal amount, String currency) {
        try {
            return psp.createPayment(UUID.fromString(paymentId), amount, currency);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS || e.getStatusCode() == HttpStatus.REQUEST_TIMEOUT) {
                throw e; // transient, retry
            }
            // Other 4xx: the provider refused this payment; retrying the same request won't change that.
            throw ApplicationFailure.newNonRetryableFailure(rejectionReason(e), REJECTED);
        }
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

    @Override
    public PspPaymentResponse cancelPayment(String pspReference) {
        try {
            return psp.cancelPayment(pspReference);
        } catch (HttpClientErrorException.NotFound e) {
            throw ApplicationFailure.newNonRetryableFailure("Provider does not know " + pspReference, UNKNOWN_PAYMENT);
        }
    }

    @Override
    public PspRefundResponse createRefund(String paymentPspReference, String refundId, BigDecimal amount, String currency) {
        try {
            return psp.createRefund(paymentPspReference, UUID.fromString(refundId), amount, currency);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS || e.getStatusCode() == HttpStatus.REQUEST_TIMEOUT) {
                throw e;
            }
            throw ApplicationFailure.newNonRetryableFailure(rejectionReason(e), REJECTED);
        }
    }

    @Override
    public PspRefundResponse fetchRefund(String pspRefundReference) {
        try {
            return psp.getRefund(pspRefundReference);
        } catch (HttpClientErrorException.NotFound e) {
            throw ApplicationFailure.newNonRetryableFailure("Provider does not know refund " + pspRefundReference, UNKNOWN_PAYMENT);
        }
    }

    @Override
    public PspPaymentResponse findByClientReference(String paymentId) {
        return psp.findByClientReference(UUID.fromString(paymentId)).orElse(null);
    }

    private static String rejectionReason(HttpClientErrorException e) {
        String body = e.getResponseBodyAsString();
        return body.isBlank() ? e.getStatusCode().toString() : body;
    }
}
