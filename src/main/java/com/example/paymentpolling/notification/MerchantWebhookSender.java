package com.example.paymentpolling.notification;

import com.example.paymentpolling.merchant.MerchantNotification;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    public MerchantWebhookSender(RestClient.Builder builder, ObjectMapper json,
                                 @Value("${demo.merchant.webhook-secret}") String secret) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = builder.requestFactory(factory).build();
        this.json = json;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public void send(String url, MerchantNotification event) {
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
