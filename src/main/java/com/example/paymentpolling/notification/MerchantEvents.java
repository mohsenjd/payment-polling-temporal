package com.example.paymentpolling.notification;

import com.example.paymentpolling.chargeback.Chargeback;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.refund.Refund;

/**
 * The webhook events we send, built from what they are about. Event ids are stable (the subject and its final status),
 * so a retry, a replay and a redelivery all carry the same id and the merchant can de-duplicate.
 */
public final class MerchantEvents {

    private MerchantEvents() {
    }

    public static MerchantNotification payment(Payment p) {
        return new MerchantNotification(p.getId() + ":" + p.getStatus(), "payment." + p.getStatus().name().toLowerCase(),
                p.getId(), p.getMerchantId(), p.getAmount(), p.getCurrency(), p.getStatus().name(),
                p.getFailureReason(), p.getFinalizedAt());
    }

    public static MerchantNotification refund(Refund r, Payment p) {
        return new MerchantNotification(r.getId() + ":" + r.getStatus(), "refund." + r.getStatus().name().toLowerCase(),
                p.getId(), p.getMerchantId(), r.getAmount(), r.getCurrency(), r.getStatus().name(), r.getFailureReason(),
                r.getFinalizedAt(), r.getId());
    }

    public static MerchantNotification chargeback(Chargeback c, Payment p) {
        return new MerchantNotification(c.id() + ":CHARGED_BACK", "payment.charged_back", p.getId(), p.getMerchantId(),
                c.amount(), c.currency(), "CHARGED_BACK", null, c.chargedBackAt(), null, c.id());
    }
}
