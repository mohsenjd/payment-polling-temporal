package com.example.paymentpolling.psp;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * HTTP client for the payment provider. The provider has no webhooks, so
 * {@link #getPayment(String)} is the only way to learn about status changes.
 */
@Component
public class PspClient {

    private final RestClient http;

    public PspClient(RestClient.Builder builder, @Value("${demo.psp.base-url}") String baseUrl) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = builder.baseUrl(baseUrl).requestFactory(factory).build();
    }

    public String createPayment(UUID clientReference, BigDecimal amount, String currency) {
        PspPaymentResponse res = http.post().uri("/payments")
                .header("Idempotency-Key", clientReference.toString())
                .body(Map.of("clientReference", clientReference.toString(), "amount", amount, "currency", currency))
                .retrieve()
                .body(PspPaymentResponse.class);
        return res.reference();
    }

    public PspPaymentResponse getPayment(String reference) {
        return http.get().uri("/payments/{ref}", reference).retrieve().body(PspPaymentResponse.class);
    }
}
