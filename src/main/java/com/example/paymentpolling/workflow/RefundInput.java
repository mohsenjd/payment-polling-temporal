package com.example.paymentpolling.workflow;

import java.math.BigDecimal;

/**
 * Input of {@link RefundWorkflow}. Config is passed in (not read inside the workflow) so a config change never
 * changes a running workflow on replay.
 *
 * @param pspRefundReference null on the first run; set after continue-as-new
 * @param pollsSoFar         across continue-as-new
 */
public record RefundInput(String refundId, String paymentId, String paymentPspReference, BigDecimal amount,
                          String currency, PollingConfig config, NotificationPolicy notifications,
                          String pspRefundReference, int pollsSoFar) {

    public static RefundInput start(String refundId, String paymentId, String paymentPspReference, BigDecimal amount,
                                    String currency, PollingConfig config, NotificationPolicy notifications) {
        return new RefundInput(refundId, paymentId, paymentPspReference, amount, currency, config, notifications, null, 0);
    }

    RefundInput continueWith(String pspRefundReference, int pollsSoFar) {
        return new RefundInput(refundId, paymentId, paymentPspReference, amount, currency, config, notifications,
                pspRefundReference, pollsSoFar);
    }
}
