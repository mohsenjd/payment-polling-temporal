package com.example.paymentpolling.notification;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.config.WebhookDeliveryProperties;
import com.example.paymentpolling.config.WebhookHealthProperties;
import com.example.paymentpolling.notification.WebhookHealthStore.Health;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * A merchant whose webhook endpoint keeps failing is told by email, twice, and then paused: automatic webhooks are
 * held instead of retried into a dead letter. A webhook the endpoint accepts again (a test, a redelivery), a new
 * callback URL, or ops resume it; the held webhooks are then sent, oldest first ("catch-up").
 */
@Service
public class WebhookHealthService {

    public enum State { HEALTHY, FAILING, PAUSED }

    /**
     * @param pausesAt     when the endpoint will be paused if it keeps failing (null unless FAILING)
     * @param heldWebhooks automatic webhooks held while paused and not delivered yet
     */
    public record Status(State state, Instant failingSince, int failedAttempts, Instant lastFailureAt, String lastError,
                         Instant lastSuccessAt, Instant pausesAt, Instant pausedAt, int heldWebhooks,
                         String contactEmail) {
    }

    /** One merchant in the ops list. */
    public record MerchantStatus(String merchantId, Status status) {
    }

    private static final Logger log = LoggerFactory.getLogger(WebhookHealthService.class);
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]{1,64}@[^@\\s]+\\.[^@\\s]+$");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final WebhookHealthStore store;
    private final WebhookDeliveryService deliveries;
    private final MerchantWebhookSender sender;
    private final EmailSender email;
    private final AuditTrail audit;
    private final TransactionTemplate tx;
    private final WebhookHealthProperties props;
    private final WebhookDeliveryProperties deliveryProps;
    private final JdbcClient jdbc;

    public WebhookHealthService(WebhookHealthStore store, WebhookDeliveryService deliveries, MerchantWebhookSender sender,
                                EmailSender email, AuditTrail audit, TransactionTemplate tx, WebhookHealthProperties props,
                                WebhookDeliveryProperties deliveryProps, JdbcClient jdbc, MeterRegistry registry) {
        this.store = store;
        this.deliveries = deliveries;
        this.sender = sender;
        this.email = email;
        this.audit = audit;
        this.tx = tx;
        this.props = props;
        this.deliveryProps = deliveryProps;
        this.jdbc = jdbc;
        Gauge.builder("webhook.endpoints.paused", store, WebhookHealthStore::countPaused)
                .description("Merchants whose webhook endpoint is paused: automatic webhooks are held").register(registry);
        Gauge.builder("webhook.endpoints.failing", store, WebhookHealthStore::countFailing)
                .description("Merchants whose webhook endpoint has failed since it last accepted one (not paused)").register(registry);
    }

    public Status status(String merchantId) {
        Health h = store.find(merchantId).orElse(Health.none(merchantId));
        State state = h.paused() ? State.PAUSED : h.failingSince() != null ? State.FAILING : State.HEALTHY;
        return new Status(state, h.failingSince(), h.failures(), h.lastFailureAt(), h.lastError(), h.lastSuccessAt(),
                state == State.FAILING ? h.failingSince().plus(props.pauseAfter()) : null, h.pausedAt(),
                store.countHeld(merchantId, since()), store.contactEmail(merchantId));
    }

    /** Failing or paused endpoints for ops; {@code state}: FAILING, PAUSED or null (both). */
    public List<MerchantStatus> troubled(String state) {
        if (state != null && !state.equals("FAILING") && !state.equals("PAUSED")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "state must be FAILING or PAUSED");
        }
        return store.troubled(state, 200).stream().map(h -> new MerchantStatus(h.merchantId(), status(h.merchantId()))).toList();
    }

    /** Where warnings go; null or blank: nobody (the status still shows). 400 for something that isn't an address. */
    public Status setContact(String merchantId, String address, Actor actor) {
        String value = address == null || address.isBlank() ? null : address.trim();
        if (value != null && (value.length() > 320 || !EMAIL.matcher(value).matches())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "email must be an email address");
        }
        tx.executeWithoutResult(s -> {
            store.setContactEmail(merchantId, value);
            audit.record(AuditEvent.of(actor, AuditAction.WEBHOOK_CONTACT_CHANGED).merchant(merchantId)
                    .detail("contact", value == null ? "(none)" : value));
        });
        return status(merchantId);
    }

    /** Ops: hold the merchant's automatic webhooks now (e.g. the merchant asked). 409 if already paused. */
    public Status pause(String merchantId, Actor actor, String note) {
        requireMerchant(merchantId);
        tx.executeWithoutResult(s -> {
            if (store.lock(merchantId).paused()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Webhooks to " + merchantId + " are already paused");
            }
            store.pause(merchantId, actor.describe());
            audit.record(AuditEvent.of(actor, AuditAction.WEBHOOK_ENDPOINT_PAUSED).merchant(merchantId).detail("note", note));
        });
        return status(merchantId);
    }

    /** Ops: send again (held webhooks follow at the next check). 409 if not paused. */
    public Status resume(String merchantId, Actor actor, String note) {
        requireMerchant(merchantId);
        if (!resumeIfPaused(merchantId, actor, "resumed by " + actor.describe(), note)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Webhooks to " + merchantId + " aren't paused");
        }
        return status(merchantId);
    }

    /** A paused endpoint accepted a test or a redelivery: it works again. */
    @EventListener
    public void onRecovered(WebhookEndpointRecovered e) {
        resumeIfPaused(e.merchantId(), Actor.SYSTEM, "your endpoint accepted a " + e.trigger().name().toLowerCase()
                + " webhook", null);
    }

    /** A new callback URL is a new endpoint: its health starts over, and a pause ends. */
    public void endpointChanged(String merchantId) {
        boolean wasPaused = resumeIfPaused(merchantId, Actor.SYSTEM, "the callback URL changed", null);
        if (!wasPaused) {
            tx.executeWithoutResult(s -> {
                store.lock(merchantId);
                store.resume(merchantId); // clears failing too
            });
        }
    }

    private boolean resumeIfPaused(String merchantId, Actor actor, String reason, String note) {
        Boolean resumed = tx.execute(s -> {
            if (!store.lock(merchantId).paused()) {
                return false;
            }
            store.resume(merchantId);
            audit.record(AuditEvent.of(actor, AuditAction.WEBHOOK_ENDPOINT_RESUMED).merchant(merchantId)
                    .detail("reason", reason).detail("note", note));
            return true;
        });
        if (Boolean.TRUE.equals(resumed)) {
            log.info("Webhooks to merchant {} resumed: {}", merchantId, reason);
        }
        return Boolean.TRUE.equals(resumed);
    }

    @Scheduled(initialDelayString = "${demo.webhook-health.check-interval}",
            fixedDelayString = "${demo.webhook-health.check-interval}")
    public void check() {
        check(Instant.now());
    }

    /** Warns or pauses failing endpoints as of {@code now}, then sends held webhooks of endpoints that work again. */
    public void check(Instant now) {
        for (Health candidate : store.troubled("FAILING", 500)) {
            try {
                tx.executeWithoutResult(s -> store.lockFailing(candidate.merchantId()).ifPresent(h -> escalate(h, now)));
            } catch (RuntimeException e) {
                // e.g. the email couldn't be sent: nothing was recorded, so the next check tries again.
                log.warn("Could not check webhook endpoint of {}: {}", candidate.merchantId(), e.toString());
            }
        }
        catchUp();
    }

    private void escalate(Health h, Instant now) {
        if (h.failures() < props.minFailures()) {
            return;
        }
        Duration failing = Duration.between(h.failingSince(), now);
        String m = h.merchantId();
        if (failing.compareTo(props.pauseAfter()) >= 0) {
            store.pause(m, Actor.SYSTEM.describe());
            audit.record(AuditEvent.of(Actor.SYSTEM, AuditAction.WEBHOOK_ENDPOINT_PAUSED).merchant(m)
                    .detail("reason", "failing since " + WHEN.format(h.failingSince()) + ", " + h.failures() + " failed attempts"));
            tell(m, "We paused webhooks to your endpoint", pausedBody(h));
            log.warn("Paused webhooks to merchant {}: failing since {} ({} failed attempts)", m, h.failingSince(), h.failures());
        } else if (failing.compareTo(props.secondWarningAfter()) >= 0 && h.warningsSent() < 2) {
            tell(m, "Webhooks to your endpoint are still failing", warningBody(h));
            store.setWarningsSent(m, 2);
        } else if (failing.compareTo(props.warnAfter()) >= 0 && h.warningsSent() < 1) {
            tell(m, "Webhooks to your endpoint are failing", warningBody(h));
            store.setWarningsSent(m, 1);
        }
    }

    private void tell(String merchantId, String subject, String body) {
        String to = store.contactEmail(merchantId);
        if (to == null) {
            log.info("Merchant {} has no webhook contact email: not told \"{}\"", merchantId, subject);
            return;
        }
        email.send(to, subject, body); // throws on failure: the transaction rolls back and the next check retries
    }

    private String warningBody(Health h) {
        return """
                Webhooks to %s have failed since %s: %d attempts, the last one: %s.

                We keep retrying each webhook for a while; ones that run out of retries are lost to you until \
                redelivered. If your endpoint keeps failing, we will pause webhooks to it on %s: we then hold them \
                instead, and send them once it works again.

                Your failed deliveries: GET /api/webhook/deliveries?failed=true
                Check your endpoint: POST /api/webhook/test
                """.formatted(sender.resolve(null, h.merchantId()), WHEN.format(h.failingSince()), h.failures(),
                h.lastError(), WHEN.format(h.failingSince().plus(props.pauseAfter())));
    }

    private String pausedBody(Health h) {
        return """
                Webhooks to %s have failed since %s (%d attempts), so we paused them. New webhooks are held, not \
                sent, and kept for %d days.

                To resume: fix your endpoint, then send a test webhook (POST /api/webhook/test). When it is accepted, \
                webhooks resume, and the held ones are sent in the order they happened. Setting a new callback URL \
                (PUT /api/webhook) resumes them too.
                """.formatted(sender.resolve(null, h.merchantId()), WHEN.format(h.failingSince()), h.failures(),
                deliveryProps.retention().toDays());
    }

    /** Held webhooks of endpoints that work again, oldest first, a batch per merchant; stops at a failure. */
    private void catchUp() {
        Instant since = since();
        for (String m : store.merchantsWithHeld(since)) {
            Health h = store.find(m).orElse(Health.none(m));
            if (h.paused() || h.failingSince() != null) {
                continue; // still paused, or failing again: wait until it accepts a webhook
            }
            int sent = 0;
            for (WebhookHealthStore.Held held : store.held(m, since, props.catchUpBatch())) {
                if (!deliveries.catchUp(m, held)) {
                    break;
                }
                sent++;
            }
            if (sent > 0) {
                log.info("Sent {} held webhook(s) to merchant {}", sent, m);
            }
        }
    }

    private void requireMerchant(String merchantId) {
        if (jdbc.sql("select count(*) from merchants where id = ?").param(merchantId).query(Integer.class).single() == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No merchant " + merchantId);
        }
    }

    private Instant since() {
        return Instant.now().minus(deliveryProps.retention());
    }
}
