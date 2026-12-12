package com.example.paymentpolling.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Limit on wrong ops (HTTP Basic) passwords per client address: {@code burst} at once, then one more every
 * {@code refillEvery}. Over it, Basic requests from that address are answered 429 before the password is checked
 * (with bcrypt that check is deliberately slow, so a flood of guesses would also burn CPU). Client addresses are
 * worked out as for the API-key limit, including {@code demo.auth-failure-limit.trusted-proxies}.
 *
 * @param knownTtl credentials that worked within this time still get in from a limited address
 */
@ConfigurationProperties("demo.ops-login-limit")
public record OpsLoginLimitProperties(boolean enabled, int burst, Duration refillEvery, int maxTrackedAddresses,
                                      Duration knownTtl) {

    public OpsLoginLimitProperties {
        if (refillEvery == null || refillEvery.isZero() || refillEvery.isNegative()) {
            refillEvery = Duration.ofSeconds(6);
        }
        if (knownTtl == null) {
            knownTtl = Duration.ofMinutes(10);
        }
        if (maxTrackedAddresses <= 0) {
            maxTrackedAddresses = 10_000;
        }
    }

    double perSecond() {
        return 1e9 / refillEvery.toNanos();
    }
}
