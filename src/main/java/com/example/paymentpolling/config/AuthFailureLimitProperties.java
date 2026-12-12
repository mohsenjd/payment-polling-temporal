package com.example.paymentpolling.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Limit on failed authentications per client address on the payment API (no key, or a key that matches no
 * merchant): a token bucket per address that refills at {@code requestsPerSecond} and holds up to {@code burst}
 * failures. Over it, requests from that address that would need a database lookup are answered 429 at once.
 *
 * @param maxTrackedAddresses memory bound: past this, addresses that have stopped failing are forgotten first,
 *                            and if all are still failing, new addresses go unlimited (but counted)
 * @param knownKeyTtl         a key that authenticated within this time is let through even from a limited address,
 *                            so a working merchant isn't locked out by bad requests sharing its address
 * @param trustedProxies      addresses or CIDR ranges of reverse proxies whose {@code X-Forwarded-For} is believed.
 *                            Empty: the TCP peer is the client, and the header is ignored (anyone can write it).
 */
@ConfigurationProperties("demo.auth-failure-limit")
public record AuthFailureLimitProperties(boolean enabled, double requestsPerSecond, int burst, int maxTrackedAddresses,
                                         Duration knownKeyTtl, List<String> trustedProxies) {

    public AuthFailureLimitProperties {
        if (knownKeyTtl == null) {
            knownKeyTtl = Duration.ofMinutes(10);
        }
        if (maxTrackedAddresses <= 0) {
            maxTrackedAddresses = 10_000;
        }
        trustedProxies = trustedProxies == null ? List.of() : List.copyOf(trustedProxies);
    }
}
