package com.example.paymentpolling.workflow;

import com.example.paymentpolling.chargeback.Chargeback;
import com.example.paymentpolling.chargeback.ChargebackStore;
import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.metrics.PaymentMetrics;
import com.example.paymentpolling.notification.CallbackUrlPolicy;
import com.example.paymentpolling.notification.EmailSender;
import com.example.paymentpolling.notification.MerchantWebhookSender;
import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.payment.PaymentRepository;
import io.temporal.activity.Activity;
import io.temporal.failure.ApplicationFailure;
import io.temporal.spring.boot.ActivityImpl;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
@ActivityImpl(taskQueues = TaskQueues.NOTIFICATIONS)
public class NotificationActivitiesImpl implements NotificationActivities {

    public static final String UNSAFE_CALLBACK_URL = "UnsafeCallbackUrl";

    private static final Logger log = LoggerFactory.getLogger(NotificationActivitiesImpl.class);

    private final PaymentRepository payments;
    private final EmailSender email;
    private final MerchantWebhookSender webhook;
    private final PaymentMetrics metrics;
    private final com.example.paymentpolling.refund.RefundRepository refunds;
    private final ChargebackStore chargebacks;

    public NotificationActivitiesImpl(PaymentRepository payments, EmailSender email, MerchantWebhookSender webhook,
                                      PaymentMetrics metrics, com.example.paymentpolling.refund.RefundRepository refunds,
                                      ChargebackStore chargebacks) {
        this.refunds = refunds;
        this.chargebacks = chargebacks;
        this.payments = payments;
        this.email = email;
        this.webhook = webhook;
        this.metrics = metrics;
    }

    @Override
    public void sendCustomerEmail(String paymentId) {
        Payment p = load(paymentId);
        String subject = switch (p.getStatus()) {
            case SUCCEEDED -> "Your payment was successful";
            case FAILED -> "Your payment could not be completed";
            case EXPIRED -> "We could not confirm your payment";
            case CANCELED -> "Your payment was canceled";
            case PENDING -> throw ApplicationFailure.newNonRetryableFailure("Payment still pending", "InvalidState");
        };
        String body = """
                Payment %s
                Amount: %s %s
                Status: %s%s
                """.formatted(p.getId(), p.getAmount(), p.getCurrency(), p.getStatus(),
                p.getFailureReason() == null ? "" : "\nReason: " + p.getFailureReason());
        attempt(NotificationChannel.CUSTOMER_EMAIL, () -> email.send(p.getCustomerEmail(), subject, body));
    }

    @Override
    public void notifyMerchant(String paymentId) {
        Payment p = load(paymentId);
        int attempt = Activity.getExecutionContext().getInfo().getAttempt();
        // Event id is stable across retries, so the merchant can safely de-duplicate.
        var event = new MerchantNotification(p.getId() + ":" + p.getStatus(), "payment." + p.getStatus().name().toLowerCase(),
                p.getId(), p.getMerchantId(), p.getAmount(), p.getCurrency(), p.getStatus().name(),
                p.getFailureReason(), p.getFinalizedAt());
        log.info("Notifying merchant {} about {} (attempt {})", p.getMerchantId(), event.eventId(), attempt);
        attempt(NotificationChannel.MERCHANT_WEBHOOK, () -> {
            try {
                webhook.send(p.getMerchantCallbackUrl(), event);
            } catch (CallbackUrlPolicy.UnsafeCallbackUrlException e) {
                // Retrying won't make the URL safe: fail now so it is dead-lettered right away.
                throw ApplicationFailure.newNonRetryableFailure(e.getMessage(), UNSAFE_CALLBACK_URL);
            }
        });
    }

    @Override
    public void sendRefundEmail(String refundId) {
        var r = loadRefund(refundId);
        Payment p = load(r.getPaymentId().toString());
        String amount = r.getAmount().toPlainString() + " " + r.getCurrency();
        String subject = switch (r.getStatus()) {
            case SUCCEEDED -> "Your refund of " + amount + " is on its way";
            case FAILED -> "We could not process your refund";
            case PENDING -> throw ApplicationFailure.newNonRetryableFailure("Refund still pending", "InvalidState");
        };
        String body = """
                Refund %s of payment %s
                Amount: %s
                Status: %s%s%s
                """.formatted(r.getId(), p.getId(), amount, r.getStatus(),
                r.getReason() == null ? "" : "\nNote from the shop: " + r.getReason(),
                r.getFailureReason() == null ? "" : "\nReason: " + r.getFailureReason());
        attempt(NotificationChannel.CUSTOMER_EMAIL, () -> email.send(p.getCustomerEmail(), subject, body));
    }

    @Override
    public void notifyMerchantOfRefund(String refundId) {
        var r = loadRefund(refundId);
        Payment p = load(r.getPaymentId().toString());
        var event = new MerchantNotification(r.getId() + ":" + r.getStatus(), "refund." + r.getStatus().name().toLowerCase(),
                p.getId(), p.getMerchantId(), r.getAmount(), r.getCurrency(), r.getStatus().name(), r.getFailureReason(),
                r.getFinalizedAt(), r.getId());
        log.info("Notifying merchant {} about {} (attempt {})", p.getMerchantId(), event.eventId(),
                Activity.getExecutionContext().getInfo().getAttempt());
        attempt(NotificationChannel.MERCHANT_WEBHOOK, () -> {
            try {
                webhook.send(p.getMerchantCallbackUrl(), event);
            } catch (CallbackUrlPolicy.UnsafeCallbackUrlException e) {
                throw ApplicationFailure.newNonRetryableFailure(e.getMessage(), UNSAFE_CALLBACK_URL);
            }
        });
    }

    @Override
    public void sendChargebackEmail(String chargebackId) {
        Chargeback c = loadChargeback(chargebackId);
        Payment p = load(c.paymentId().toString());
        String body = """
                Payment %s
                Amount: %s %s
                Your bank reversed this payment on %s, and %s %s was returned to you.
                If you didn't ask your bank for this, please contact them.
                """.formatted(p.getId(), p.getAmount(), p.getCurrency(), c.chargedBackAt(), c.amount().toPlainString(),
                c.currency());
        attempt(NotificationChannel.CUSTOMER_EMAIL, () -> email.send(p.getCustomerEmail(), "Your payment was reversed by your bank", body));
    }

    @Override
    public void notifyMerchantOfChargeback(String chargebackId) {
        Chargeback c = loadChargeback(chargebackId);
        Payment p = load(c.paymentId().toString());
        var event = new MerchantNotification(c.id() + ":CHARGED_BACK", "payment.charged_back", p.getId(), p.getMerchantId(),
                c.amount(), c.currency(), "CHARGED_BACK", null, c.chargedBackAt(), null, c.id());
        log.info("Notifying merchant {} about {} (attempt {})", p.getMerchantId(), event.eventId(),
                Activity.getExecutionContext().getInfo().getAttempt());
        attempt(NotificationChannel.MERCHANT_WEBHOOK, () -> {
            try {
                webhook.send(p.getMerchantCallbackUrl(), event);
            } catch (CallbackUrlPolicy.UnsafeCallbackUrlException e) {
                throw ApplicationFailure.newNonRetryableFailure(e.getMessage(), UNSAFE_CALLBACK_URL);
            }
        });
    }

    private Chargeback loadChargeback(String chargebackId) {
        return chargebacks.find(UUID.fromString(chargebackId))
                .orElseThrow(() -> ApplicationFailure.newNonRetryableFailure("No chargeback " + chargebackId, "NotFound"));
    }

    private com.example.paymentpolling.refund.Refund loadRefund(String refundId) {
        return refunds.findById(UUID.fromString(refundId))
                .orElseThrow(() -> ApplicationFailure.newNonRetryableFailure("No refund " + refundId, "NotFound"));
    }

    private void attempt(NotificationChannel channel, Runnable send) {
        try {
            send.run();
            metrics.notificationAttempt(channel, "sent");
        } catch (RuntimeException e) {
            metrics.notificationAttempt(channel, "failed");
            throw e; // retried by Temporal until the retry window ends, then dead-lettered
        }
    }

    private Payment load(String paymentId) {
        return payments.findById(UUID.fromString(paymentId))
                .orElseThrow(() -> ApplicationFailure.newNonRetryableFailure("No payment " + paymentId, "NotFound"));
    }
}
