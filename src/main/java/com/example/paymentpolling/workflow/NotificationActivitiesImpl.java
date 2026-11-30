package com.example.paymentpolling.workflow;

import com.example.paymentpolling.merchant.MerchantNotification;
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

    private static final Logger log = LoggerFactory.getLogger(NotificationActivitiesImpl.class);

    private final PaymentRepository payments;
    private final EmailSender email;
    private final MerchantWebhookSender webhook;

    public NotificationActivitiesImpl(PaymentRepository payments, EmailSender email, MerchantWebhookSender webhook) {
        this.payments = payments;
        this.email = email;
        this.webhook = webhook;
    }

    @Override
    public void sendCustomerEmail(String paymentId) {
        Payment p = load(paymentId);
        String subject = switch (p.getStatus()) {
            case SUCCEEDED -> "Your payment was successful";
            case FAILED -> "Your payment could not be completed";
            case EXPIRED -> "We could not confirm your payment";
            case PENDING -> throw ApplicationFailure.newNonRetryableFailure("Payment still pending", "InvalidState");
        };
        email.send(p.getCustomerEmail(), subject, """
                Payment %s
                Amount: %s %s
                Status: %s%s
                """.formatted(p.getId(), p.getAmount(), p.getCurrency(), p.getStatus(),
                p.getFailureReason() == null ? "" : "\nReason: " + p.getFailureReason()));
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
        webhook.send(p.getMerchantCallbackUrl(), event);
    }

    private Payment load(String paymentId) {
        return payments.findById(UUID.fromString(paymentId))
                .orElseThrow(() -> ApplicationFailure.newNonRetryableFailure("No payment " + paymentId, "NotFound"));
    }
}
