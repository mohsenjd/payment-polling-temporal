package com.example.paymentpolling.notification;

import com.example.paymentpolling.merchant.MerchantNotification;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.UncheckedIOException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import org.springframework.http.MediaType;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * POSTs a signed JSON event to the merchant's callback URL. Any non-2xx throws, so the activity retries. Each attempt
 * is signed afresh with the current time (see {@link WebhookSignature}), so a retried delivery stays valid while a
 * copy captured in transit expires. Internal addresses are refused twice: by {@link CallbackUrlPolicy} before
 * sending, and by the client's resolver for the connection itself. Every attempt is written to the {@link WebhookDeliveryLog}, delivered or not.
 */
@Component
public class MerchantWebhookSender {

    private final RestClient http;
    private final ObjectMapper json;
    private final WebhookSecrets secrets;
    private final CallbackUrlPolicy policy;
    private final MerchantWebhookStore store;
    private final String appDefaultUrl;
    private final WebhookDeliveryLog deliveries;
    private WebhookHealthStore health;
    private org.springframework.context.ApplicationEventPublisher events;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MerchantWebhookSender.class);

    @org.springframework.beans.factory.annotation.Autowired
    public MerchantWebhookSender(RestClient.Builder builder, ObjectMapper json, CallbackUrlPolicy policy,
                                 WebhookSecrets secrets, MerchantWebhookStore store, WebhookDeliveryLog deliveries,
                                 @org.springframework.beans.factory.annotation.Value("${demo.default-merchant-callback-url}") String appDefaultUrl) {
        this(builder, json, policy, secrets, store, deliveries, appDefaultUrl, java.net.InetAddress::getAllByName);
    }

    /** Endpoint health (V17): attempts to the merchant's endpoint update it, and a paused endpoint holds automatic webhooks. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void health(WebhookHealthStore health, org.springframework.context.ApplicationEventPublisher events) {
        this.health = health;
        this.events = events;
    }

    MerchantWebhookSender(RestClient.Builder builder, ObjectMapper json, CallbackUrlPolicy policy,
                          WebhookSecrets secrets, MerchantWebhookStore store, WebhookDeliveryLog deliveries,
                          String appDefaultUrl, CheckedDnsResolver.Lookup lookup) {
        this.store = store;
        this.deliveries = deliveries;
        this.appDefaultUrl = appDefaultUrl;
        this.policy = policy;
        this.http = builder.requestFactory(new HttpComponentsClientHttpRequestFactory(httpClient(
                new CheckedDnsResolver(lookup, java.net.URI.create(appDefaultUrl).getHost())))).build();
        this.json = json;
        this.secrets = secrets;
    }

    /**
     * The client every webhook goes through. Its resolver refuses internal addresses for the connection itself (see
     * {@link CheckedDnsResolver}); it follows no redirects (a public URL can't bounce the POST inward), keeps no
     * cookies, ignores proxy settings from the environment, and never retries by itself (Temporal does).
     */
    private static org.apache.hc.client5.http.classic.HttpClient httpClient(CheckedDnsResolver dns) {
        var timeouts = org.apache.hc.client5.http.config.ConnectionConfig.custom()
                .setConnectTimeout(Timeout.of(com.example.paymentpolling.workflow.CallTimeouts.CONNECT))
                .setSocketTimeout(Timeout.of(com.example.paymentpolling.workflow.CallTimeouts.READ))
                .build();
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(dns)
                .setDefaultConnectionConfig(timeouts)
                .setMaxConnTotal(50)
                .setMaxConnPerRoute(5)
                .build();
        return HttpClients.custom()
                .setConnectionManager(connections)
                .setDefaultRequestConfig(org.apache.hc.client5.http.config.RequestConfig.custom()
                        .setResponseTimeout(Timeout.of(com.example.paymentpolling.workflow.CallTimeouts.READ))
                        .setRedirectsEnabled(false).build())
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableAuthCaching()
                .disableAutomaticRetries()
                .setUserAgent("payment-polling-webhooks/1")
                .build();
    }

    /**
     * @param url the payment's own callback URL; null: the merchant's URL as it is now, else the app default
     * @throws CallbackUrlPolicy.UnsafeCallbackUrlException if the URL may not be called (final; don't retry)
     */
    public void send(String url, MerchantNotification event) {
        send(url, event, null);
    }

    /**
     * @param trigger what sent it; null: from a notification activity (a dead-letter replay if its workflow is one)
     */
    public void send(String url, MerchantNotification event, WebhookDeliveryLog.Trigger trigger) {
        Integer attempt = null;
        if (trigger == null) {
            trigger = WebhookDeliveryLog.Trigger.AUTOMATIC;
            try {
                var info = io.temporal.activity.Activity.getExecutionContext().getInfo();
                attempt = info.getAttempt();
                if ("NotificationReplayWorkflow".equals(info.getWorkflowType())) {
                    trigger = WebhookDeliveryLog.Trigger.REPLAY;
                }
            } catch (RuntimeException notInAnActivity) {
                // e.g. a unit test: AUTOMATIC without an attempt number
            }
        }
        boolean toEndpoint; // a payment's own URL is not "the endpoint", unless it is the same URL
        if (url == null) {
            url = resolve(null, event.merchantId());
            toEndpoint = true;
        } else {
            toEndpoint = health != null && url.equals(resolve(null, event.merchantId()));
        }
        if (trigger == WebhookDeliveryLog.Trigger.AUTOMATIC && toEndpoint && health != null
                && health.paused(event.merchantId())) {
            // Held, not sent: the notification is done (no retries, no dead letter); sent once the endpoint is resumed.
            record(url, event, trigger, attempt, false, null, DeliveryErrors.HELD, 0, true);
            throw new WebhookPausedException(event.merchantId(), event.eventId());
        }
        long start = System.nanoTime();
        Integer status = null;
        String error = null;
        try {
            status = deliver(url, event);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            status = e.getStatusCode().value();
            error = DeliveryErrors.describe(e);
            throw e;
        } catch (RuntimeException e) {
            error = DeliveryErrors.describe(e); // a category, never the raw text (it goes to the merchant)
            throw e;
        } finally {
            record(url, event, trigger, attempt, error == null, status, error,
                    (int) Duration.ofNanos(System.nanoTime() - start).toMillis(), false);
            if (toEndpoint) {
                updateHealth(event.merchantId(), error, trigger);
            }
        }
    }

    private void updateHealth(String merchantId, String error, WebhookDeliveryLog.Trigger trigger) {
        if (health == null) {
            return;
        }
        try {
            if (error != null) {
                health.failed(merchantId, error);
            } else if (health.succeeded(merchantId)) {
                events.publishEvent(new WebhookEndpointRecovered(merchantId, trigger));
            }
        } catch (RuntimeException e) {
            // Never fail (or retry) a delivery because its health couldn't be updated.
            log.warn("Could not update webhook endpoint health of {}: {}", merchantId, e.toString());
        }
    }

    /** Where a webhook for this merchant goes: the payment's own URL, else the merchant's as it is now, else the app's. */
    public String resolve(String paymentUrl, String merchantId) {
        return paymentUrl != null ? paymentUrl : store.url(merchantId).orElse(appDefaultUrl);
    }

    private void record(String url, MerchantNotification event, WebhookDeliveryLog.Trigger trigger, Integer attempt,
                        boolean delivered, Integer status, String error, int millis, boolean held) {
        if (deliveries == null) {
            return;
        }
        try {
            deliveries.record(event.merchantId(), event.eventId(), event.type(), event.paymentId(), event.refundId(),
                    event.chargebackId(), url, trigger, attempt, delivered, status, error, millis, held);
        } catch (RuntimeException e) {
            // Never fail (or retry) a delivery because its log entry couldn't be written.
            log.warn("Could not record webhook delivery of {}: {}", event.eventId(), e.toString());
        }
    }

    private int deliver(String url, MerchantNotification event) {
        // Re-checked on every attempt: the host may resolve differently than when the payment was created,
        // and rows stored before the check existed were never validated.
        try {
            policy.problem(url).ifPresent(problem -> {
                throw new CallbackUrlPolicy.UnsafeCallbackUrlException("Merchant callback URL " + problem);
            });
        } catch (UnknownHostException e) {
            throw new UncheckedIOException("Merchant callback host does not resolve (will retry)", e);
        }
        String body;
        try {
            body = json.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return http.post().uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Event-Id", event.eventId())          // merchants de-duplicate on this
                .header(WebhookSignature.HEADER,                 // merchants verify authenticity and age with this
                        WebhookSignature.sign(body, Instant.now(), secrets.forMerchant(event.merchantId())))
                .body(body)
                .retrieve()
                .toBodilessEntity().getStatusCode().value();
    }
}
