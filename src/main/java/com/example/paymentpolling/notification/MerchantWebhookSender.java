package com.example.paymentpolling.notification;

import com.example.paymentpolling.merchant.MerchantNotification;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.UncheckedIOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** POSTs a signed JSON event to the merchant's callback URL. Any non-2xx throws, so the activity retries. */
@Component
public class MerchantWebhookSender {

    private final RestClient http;
    private final ObjectMapper json;
    private final byte[] secret;
    private final CallbackUrlPolicy policy;

    public MerchantWebhookSender(RestClient.Builder builder, ObjectMapper json, CallbackUrlPolicy policy,
                                 @Value("${demo.merchant.webhook-secret}") String secret) {
        this.policy = policy;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = builder.requestFactory(factory).build();
        this.json = json;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * @throws CallbackUrlPolicy.UnsafeCallbackUrlException if the URL may not be called (final; don't retry)
     */
    public void send(String url, MerchantNotification event) {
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
                .header("X-Signature", "sha256=" + hmac(body))  // merchants verify authenticity with this
                .body(body)
                .retrieve()
                .toBodilessEntity();
    }

    private String hmac(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
