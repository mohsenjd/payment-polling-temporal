package com.example.paymentpolling.psp;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * HTTP client for the payment provider. The provider has no webhooks, so we learn about status
 * changes by polling: one payment at a time ({@link #getPayment(String)}) or in bulk ({@link #listChanges}).
 */
@Component
public class PspClient {

    private final RestClient http;

    public PspClient(RestClient.Builder builder, @Value("${demo.psp.base-url}") String baseUrl) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(com.example.paymentpolling.workflow.CallTimeouts.CONNECT);
        factory.setReadTimeout(com.example.paymentpolling.workflow.CallTimeouts.READ);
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

    /**
     * Asks the provider to cancel a payment that hasn't settled. Returns the payment as it is afterwards: CANCELED,
     * or, when the provider answers 409 because it already settled, its final status (a cancel that came too late).
     * A 404 (unknown reference) is thrown as {@link HttpClientErrorException.NotFound}.
     */
    public PspPaymentResponse cancelPayment(String reference) {
        try {
            return http.post().uri("/payments/{ref}/cancel", reference).retrieve().body(PspPaymentResponse.class);
        } catch (HttpClientErrorException.Conflict e) {
            return e.getResponseBodyAs(PspPaymentResponse.class);
        }
    }

    /** Refunds (part of) a payment. Idempotent by {@code refundId}: a retry returns the same refund. */
    public PspRefundResponse createRefund(String paymentReference, UUID refundId, BigDecimal amount, String currency) {
        return http.post().uri("/payments/{ref}/refunds", paymentReference)
                .header("Idempotency-Key", refundId.toString())
                .body(Map.of("amount", amount, "currency", currency))
                .retrieve()
                .body(PspRefundResponse.class);
    }

    public PspRefundResponse getRefund(String reference) {
        return http.get().uri("/refunds/{ref}", reference).retrieve().body(PspRefundResponse.class);
    }

    public PspPaymentResponse getPayment(String reference) {
        return http.get().uri("/payments/{ref}", reference).retrieve().body(PspPaymentResponse.class);
    }

    /**
     * Finds a payment by our own id (the client reference we sent on create), for payments whose create
     * response we never received. Real providers offer this as a search by merchant reference.
     *
     * @return the payment, or empty if the provider has none
     */
    public Optional<PspPaymentResponse> findByClientReference(UUID clientReference) {
        try {
            return Optional.ofNullable(http.get().uri(b -> b.path("/payments").queryParam("clientReference", clientReference).build())
                    .retrieve().body(PspPaymentResponse.class));
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
    }

    /**
     * Payments whose status changed at or after {@code since}, oldest first. Pass the previous page's
     * {@code nextCursor} to continue; the cursor makes paging stable even when many changes share a timestamp.
     */
    public PspChangesPage listChanges(Instant since, String cursor, int limit) {
        return http.get().uri(b -> {
                    b.path("/payments/changes").queryParam("since", since.toString()).queryParam("limit", limit);
                    if (cursor != null) {
                        b.queryParam("cursor", cursor);
                    }
                    return b.build();
                })
                .retrieve()
                .body(PspChangesPage.class);
    }

    /** One page of the settlement report for a UTC day. Pass the previous page's {@code nextCursor} to continue. */
    public PspSettlementPage settlementReport(java.time.LocalDate date, String cursor, int limit) {
        return http.get().uri(b -> {
                    b.path("/settlements").queryParam("date", date.toString()).queryParam("limit", limit);
                    if (cursor != null) {
                        b.queryParam("cursor", cursor);
                    }
                    return b.build();
                })
                .retrieve()
                .body(PspSettlementPage.class);
    }
}
