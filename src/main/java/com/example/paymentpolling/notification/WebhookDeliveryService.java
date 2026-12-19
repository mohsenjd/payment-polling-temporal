package com.example.paymentpolling.notification;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.chargeback.ChargebackStore;
import com.example.paymentpolling.config.WebhookDeliveryProperties;
import com.example.paymentpolling.deadletter.DeadLetter;
import com.example.paymentpolling.deadletter.DeadLetterRepository;
import com.example.paymentpolling.deadletter.DeadLetterService;
import com.example.paymentpolling.deadletter.DeadLetterStatus;
import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.merchant.MerchantNotification;
import com.example.paymentpolling.notification.WebhookDeliveryLog.Delivery;
import com.example.paymentpolling.notification.WebhookDeliveryLog.Trigger;
import com.example.paymentpolling.payment.Payment;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.refund.RefundRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

/** What happened to a merchant's webhooks, and redelivering one on the merchant's request. */
@Service
public class WebhookDeliveryService {

    public static final int MAX_LIMIT = 200;

    private static final Logger log = LoggerFactory.getLogger(WebhookDeliveryService.class);

    private final WebhookDeliveryLog deliveries;
    private final WebhookDeliveryProperties props;
    private final MerchantWebhookSender sender;
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final ChargebackStore chargebacks;
    private final DeadLetterRepository deadLetters;
    private final DeadLetterService deadLetterService;
    private final AuditTrail audit;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final WebhookSendLimiter limiter;
    private final Clock clock = Clock.systemUTC();

    public WebhookDeliveryService(WebhookDeliveryLog deliveries, WebhookDeliveryProperties props,
                                  MerchantWebhookSender sender, PaymentRepository payments, RefundRepository refunds,
                                  ChargebackStore chargebacks, DeadLetterRepository deadLetters,
                                  DeadLetterService deadLetterService, AuditTrail audit,
                                  org.springframework.transaction.support.TransactionTemplate tx,
                                  WebhookSendLimiter limiter) {
        this.limiter = limiter;
        this.tx = tx;
        this.deliveries = deliveries;
        this.props = props;
        this.sender = sender;
        this.payments = payments;
        this.refunds = refunds;
        this.chargebacks = chargebacks;
        this.deadLetters = deadLetters;
        this.deadLetterService = deadLetterService;
        this.audit = audit;
    }

    /** {@code next}: pass as {@code before} for the next page; null on the last one. */
    public record Page(List<Delivery> deliveries, Long next) {
    }

    /**
     * @param deadLetterResolved the dead letter this redelivery closed, if the event had one open
     */
    public record Redelivery(boolean delivered, String url, String eventId, Integer status, String error,
                             UUID deadLetterResolved) {
    }

    public Page list(String merchantId, String eventType, Boolean failed, UUID paymentId, Long before, Integer limit) {
        int n = limit == null ? 50 : limit;
        if (n < 1 || n > MAX_LIMIT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and " + MAX_LIMIT);
        }
        List<Delivery> page = deliveries.list(merchantId,
                new WebhookDeliveryLog.Filter(eventType, failed, paymentId, before, since(), n + 1));
        boolean more = page.size() > n;
        List<Delivery> items = more ? page.subList(0, n) : page;
        return new Page(items, more ? items.get(n - 1).id() : null);
    }

    /** Every attempt at one event, oldest first; 404 if there is none (in the retention window) for this merchant. */
    public List<Delivery> event(String merchantId, String eventId) {
        List<Delivery> attempts = deliveries.forEvent(merchantId, eventId, since());
        if (attempts.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No deliveries of event " + eventId);
        }
        return attempts;
    }

    /**
     * Sends the event again now, rebuilt from what it is about, to the URL it would go to now and signed with the
     * current secrets. Its id is unchanged, so a merchant that already has it de-duplicates. If it was dead-lettered,
     * a successful redelivery resolves the dead letter, so ops don't replay it a second time.
     */
    public Redelivery redeliver(String merchantId, String eventId, Actor actor) {
        List<Delivery> attempts = event(merchantId, eventId);
        if (eventId.startsWith("test-")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Test events aren't redelivered: send a new one with POST /api/webhook/test");
        }
        Delivery last = attempts.get(attempts.size() - 1);
        Rebuilt rebuilt = rebuild(merchantId, last);
        if (!rebuilt.event().eventId().equals(eventId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Event " + eventId + " can no longer be rebuilt as it was");
        }
        limiter.acquire(merchantId); // 429 before anything is sent; taken at once, so parallel requests can't slip past
        String url = sender.resolve(rebuilt.paymentUrl(), merchantId);
        Redelivery result;
        try {
            sender.send(url, rebuilt.event(), Trigger.REDELIVERY);
            result = new Redelivery(true, url, eventId, 200, null, resolveDeadLetter(last, eventId, actor));
        } catch (RestClientResponseException e) {
            result = new Redelivery(false, url, eventId, e.getStatusCode().value(), DeliveryErrors.describe(e), null);
        } catch (RuntimeException e) {
            result = new Redelivery(false, url, eventId, null, DeliveryErrors.describe(e), null);
        }
        Redelivery done = result;
        tx.executeWithoutResult(s -> audit.record(AuditEvent.of(actor, AuditAction.WEBHOOK_REDELIVERED).merchant(merchantId)
                .payment(last.paymentId()).refund(last.refundId()).subject(eventId)
                .detail("event", eventId).detail("delivered", done.delivered())
                .detail("deadLetter", done.deadLetterResolved())));
        return result;
    }

    /**
     * Sends a webhook held while the endpoint was paused (see {@link WebhookHealthService}), as it would be built
     * now. If what it said has changed (e.g. an expired payment accepted since), it is marked superseded instead: the
     * newer event has its own delivery.
     *
     * @return whether the endpoint accepted it (superseded counts as done)
     */
    public boolean catchUp(String merchantId, WebhookHealthStore.Held held) {
        Rebuilt rebuilt;
        try {
            rebuilt = rebuild(merchantId, held.eventId(), held.paymentId(), held.refundId(), held.chargebackId());
        } catch (ResponseStatusException gone) {
            rebuilt = null;
        }
        String url = sender.resolve(rebuilt == null ? null : rebuilt.paymentUrl(), merchantId);
        if (rebuilt == null || !rebuilt.event().eventId().equals(held.eventId())) {
            deliveries.record(merchantId, held.eventId(), rebuilt == null ? "unknown" : rebuilt.event().type(),
                    held.paymentId(), held.refundId(), held.chargebackId(), url, Trigger.CATCH_UP, null, false, null,
                    DeliveryErrors.SUPERSEDED, 0);
            return true;
        }
        try {
            sender.send(url, rebuilt.event(), Trigger.CATCH_UP);
            return true;
        } catch (RuntimeException e) {
            return false; // recorded by the sender, and the endpoint is failing again: catch-up stops until it recovers
        }
    }

    private record Rebuilt(MerchantNotification event, String paymentUrl) {
    }

    private Rebuilt rebuild(String merchantId, Delivery d) {
        return rebuild(merchantId, d.eventId(), d.paymentId(), d.refundId(), d.chargebackId());
    }

    private Rebuilt rebuild(String merchantId, String eventId, UUID paymentId, UUID refundId, UUID chargebackId) {
        MerchantNotification event;
        Payment p;
        if (chargebackId != null) {
            var c = chargebacks.find(chargebackId).orElseThrow(() -> gone(eventId));
            p = payment(c.paymentId(), eventId);
            event = MerchantEvents.chargeback(c, p);
        } else if (refundId != null) {
            var r = refunds.findById(refundId).orElseThrow(() -> gone(eventId));
            p = payment(r.getPaymentId(), eventId);
            event = MerchantEvents.refund(r, p);
        } else if (paymentId != null) {
            p = payment(paymentId, eventId);
            event = MerchantEvents.payment(p);
        } else {
            throw gone(eventId);
        }
        if (!p.getMerchantId().equals(merchantId)) {
            throw gone(eventId); // can't happen (deliveries are per merchant), but never send one merchant's data to another
        }
        return new Rebuilt(event, p.getMerchantCallbackUrl());
    }

    private Payment payment(UUID id, String eventId) {
        return payments.findById(id).orElseThrow(() -> gone(eventId));
    }

    private static ResponseStatusException gone(String eventId) {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Event " + eventId + " can't be rebuilt");
    }

    private UUID resolveDeadLetter(Delivery d, String eventId, Actor actor) {
        Optional<DeadLetter> open = d.chargebackId() != null
                ? deadLetters.findByChargebackIdAndChannelAndStatus(d.chargebackId(), NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN)
                : d.refundId() != null
                ? deadLetters.findByRefundIdAndChannelAndStatus(d.refundId(), NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN)
                : deadLetters.findByPaymentIdAndChannelAndRefundIdIsNullAndChargebackIdIsNullAndStatus(d.paymentId(),
                        NotificationChannel.MERCHANT_WEBHOOK, DeadLetterStatus.OPEN);
        if (open.isEmpty()) {
            return null;
        }
        try {
            deadLetterService.resolve(open.get().getId(), "Redelivered by " + actor.describe() + " (event " + eventId + ")", actor);
            return open.get().getId();
        } catch (RuntimeException e) {
            // Closed meanwhile (an ops replay or resolve): the event was delivered either way.
            log.info("Dead letter {} not resolved after redelivery of {}: {}", open.get().getId(), eventId, e.toString());
            return null;
        }
    }

    @Scheduled(initialDelayString = "${demo.webhook-deliveries.cleanup-interval}",
            fixedDelayString = "${demo.webhook-deliveries.cleanup-interval}")
    public void cleanUp() {
        int deleted = deliveries.deleteOlderThan(since());
        if (deleted > 0) {
            log.info("Deleted {} webhook delivery attempts older than {}", deleted, props.retention());
        }
    }

    private Instant since() {
        return clock.instant().minus(props.retention());
    }
}
