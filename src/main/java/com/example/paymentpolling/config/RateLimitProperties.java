package com.example.paymentpolling.config;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Per-merchant limit on the payment API: a token bucket that refills at {@code requestsPerSecond} and holds up to
 * {@code burst} requests. {@code merchants} overrides it for a merchant (e.g. one with more traffic).
 */
@ConfigurationProperties("demo.rate-limit")
public record RateLimitProperties(boolean enabled, double requestsPerSecond, int burst, Map<String, Limit> merchants) {

    public record Limit(double requestsPerSecond, int burst) {
    }

    public RateLimitProperties {
        merchants = merchants == null ? Map.of() : Map.copyOf(merchants);
    }

    Limit limitFor(String merchantId) {
        return merchants.getOrDefault(merchantId, new Limit(requestsPerSecond, burst));
    }
}
