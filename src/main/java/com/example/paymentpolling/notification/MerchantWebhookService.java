package com.example.paymentpolling.notification;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.merchant.MerchantNotification;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

/** A merchant's own webhook settings: its default URL, its signing secrets, and a test delivery. */
@Service
public class MerchantWebhookService {

    /** Active secrets a merchant may have at once: enough to rotate, not a pile of forgotten ones. */
    static final int MAX_ACTIVE_SECRETS = 3;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final MerchantWebhookStore store;
    private final WebhookSecrets secrets;
    private final CallbackUrlPolicy policy;
    private final MerchantWebhookSender sender;
    private final AuditTrail audit;
    private final TransactionTemplate tx;
    private final String appDefaultUrl;
    private final WebhookSendLimiter limiter;
    private WebhookHealthService health;

    /** Set after construction: the health service needs the sender this service also uses. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void health(@org.springframework.context.annotation.Lazy WebhookHealthService health) {
        this.health = health;
    }

    public MerchantWebhookService(MerchantWebhookStore store, WebhookSecrets secrets, CallbackUrlPolicy policy,
                                  MerchantWebhookSender sender, AuditTrail audit, TransactionTemplate tx,
                                  WebhookSendLimiter limiter,
                                  @Value("${demo.default-merchant-callback-url}") String appDefaultUrl) {
        this.limiter = limiter;
        this.store = store;
        this.secrets = secrets;
        this.policy = policy;
        this.sender = sender;
        this.audit = audit;
        this.tx = tx;
        this.appDefaultUrl = appDefaultUrl;
    }

    public record SecretInfo(UUID id, Instant createdAt) {
    }

    /**
     * {@code url}: the merchant's own (null: none set, the app default is used). {@code secretsSource}: DATABASE (its
     * own), CONFIGURATION or DEFAULT. {@code secrets}: its own active ones, newest first, never their values.
     */
    public record Settings(String url, String effectiveUrl, String secretsSource, List<SecretInfo> secrets,
                           WebhookHealthService.Status health) {
    }

    public record NewSecret(UUID id, String secret, Instant createdAt) {
    }

    public record TestResult(boolean delivered, String url, String eventId, Integer status, String error) {
    }

    public Settings settings(String merchantId) {
        String own = store.url(merchantId).orElse(null);
        List<MerchantWebhookStore.StoredSecret> active = store.active(merchantId);
        return new Settings(own, own == null ? appDefaultUrl : own, secrets.source(merchantId),
                active.stream().map(s -> new SecretInfo(s.id(), s.createdAt())).toList(),
                health == null ? null : health.status(merchantId));
    }

    /** {@code url} null or blank: back to the app default. 400 for a URL we won't call. */
    public Settings setUrl(String merchantId, String url, Actor actor) {
        String value = url == null || url.isBlank() ? null : url.trim();
        if (value != null) {
            if (value.length() > 2048) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "url must be at most 2048 characters");
            }
            try {
                policy.problem(value).ifPresent(p -> {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "url " + p);
                });
            } catch (UnknownHostException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "url: host " + e.getMessage() + " does not resolve");
            }
        }
        String before = store.url(merchantId).orElse(null);
        tx.executeWithoutResult(s -> {
            store.setUrl(merchantId, value);
            audit.record(AuditEvent.of(actor, AuditAction.WEBHOOK_URL_CHANGED).merchant(merchantId)
                    .detail("url", value == null ? "(app default)" : value));
        });
        if (health != null && !java.util.Objects.equals(before, value)) {
            health.endpointChanged(merchantId); // a new endpoint: its health starts over, and a pause ends
        }
        return settings(merchantId);
    }

    /** A new secret, shown once. It signs at once, alongside the others, until retired. */
    public NewSecret createSecret(String merchantId, Actor actor) {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String secret = "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        MerchantWebhookStore.StoredSecret saved = tx.execute(s -> {
            store.lockMerchant(merchantId);
            if (store.active(merchantId).size() >= MAX_ACTIVE_SECRETS) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "At most " + MAX_ACTIVE_SECRETS
                        + " active webhook secrets: retire one you no longer verify with first");
            }
            MerchantWebhookStore.StoredSecret added = store.add(merchantId, secrets.encrypt(merchantId, secret));
            audit.record(AuditEvent.of(actor, AuditAction.WEBHOOK_SECRET_CREATED).merchant(merchantId).subject(added.id()));
            return added;
        });
        return new NewSecret(saved.id(), secret, saved.createdAt());
    }

    /**
     * Stops signing with it. 404 if it isn't this merchant's active secret; 409 for the last one, which would put the
     * merchant back on the app-wide secret without its knowing.
     */
    public void retireSecret(String merchantId, UUID id, Actor actor) {
        tx.executeWithoutResult(s -> {
            store.lockMerchant(merchantId);
            List<MerchantWebhookStore.StoredSecret> active = store.active(merchantId);
            if (active.stream().noneMatch(a -> a.id().equals(id))) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No active webhook secret " + id);
            }
            if (active.size() == 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "This is your last webhook secret: create its replacement first, then retire this one");
            }
            store.retire(merchantId, id);
            audit.record(AuditEvent.of(actor, AuditAction.WEBHOOK_SECRET_RETIRED).merchant(merchantId).subject(id));
        });
    }

    /** Sends a signed {@code webhook.test} event to the merchant's URL now, once, and says how it went. */
    public TestResult test(String merchantId) {
        limiter.acquire(merchantId); // 429 before anything is sent
        String url = settings(merchantId).effectiveUrl();
        String eventId = "test-" + UUID.randomUUID();
        var event = new MerchantNotification(eventId, "webhook.test", null, merchantId, null, null, "TEST", null, Instant.now());
        try {
            sender.send(url, event, WebhookDeliveryLog.Trigger.TEST);
            return new TestResult(true, url, eventId, 200, null);
        } catch (RestClientResponseException e) {
            return new TestResult(false, url, eventId, e.getStatusCode().value(), DeliveryErrors.describe(e));
        } catch (RuntimeException e) {
            return new TestResult(false, url, eventId, null, DeliveryErrors.describe(e));
        }
    }
}
