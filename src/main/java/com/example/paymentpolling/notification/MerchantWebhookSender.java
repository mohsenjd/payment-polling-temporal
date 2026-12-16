package com.example.paymentpolling.notification;

import com.example.paymentpolling.merchant.MerchantNotification;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.UncheckedIOException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * POSTs a signed JSON event to the merchant's callback URL. Any non-2xx throws, so the activity retries. Each attempt
 * is signed afresh with the current time (see {@link WebhookSignature}), so a retried delivery stays valid while a
 * copy captured in transit expires.
 */
@Component
public class MerchantWebhookSender {

    private final RestClient http;
    private final ObjectMapper json;
    private final WebhookSecrets secrets;
    private final CallbackUrlPolicy policy;
    private final MerchantWebhookStore store;
    private final String appDefaultUrl;

    public MerchantWebhookSender(RestClient.Builder builder, ObjectMapper json, CallbackUrlPolicy policy,
                                 WebhookSecrets secrets, MerchantWebhookStore store,
                                 @org.springframework.beans.factory.annotation.Value("${demo.default-merchant-callback-url}") String appDefaultUrl) {
        this.store = store;
        this.appDefaultUrl = appDefaultUrl;
        this.policy = policy;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(com.example.paymentpolling.workflow.CallTimeouts.CONNECT);
        factory.setReadTimeout(com.example.paymentpolling.workflow.CallTimeouts.READ);
        this.http = builder.requestFactory(factory).build();
        this.json = json;
        this.secrets = secrets;
    }

    /**
     * @param url the payment's own callback URL; null: the merchant's URL as it is now, else the app default
     * @throws CallbackUrlPolicy.UnsafeCallbackUrlException if the URL may not be called (final; don't retry)
     */
    public void send(String url, MerchantNotification event) {
        if (url == null) {
            url = store.url(event.merchantId()).orElse(appDefaultUrl);
        }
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
        http.post().uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Event-Id", event.eventId())          // merchants de-duplicate on this
                .header(WebhookSignature.HEADER,                 // merchants verify authenticity and age with this
                        WebhookSignature.sign(body, Instant.now(), secrets.forMerchant(event.merchantId())))
                .body(body)
                .retrieve()
                .toBodilessEntity();
    }
}
