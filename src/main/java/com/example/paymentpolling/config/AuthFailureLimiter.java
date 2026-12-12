package com.example.paymentpolling.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Failed authentications per client address, in this app's memory. Each failure (no API key, or one that matches
 * no merchant) takes a token from the address's bucket; while it is empty, the payment API answers that address
 * 429 before looking anything up. So a key-guessing script or a client with a broken key can't load the database
 * every merchant depends on.
 *
 * <p>A key that authenticated recently ({@link #rememberKey}) is still let through from a limited address, so a
 * working merchant behind the same NAT or proxy as a broken client keeps working. Only hashes are kept.
 *
 * <p>Per app instance, like the merchant limit; the README's production notes say to also limit at the gateway.
 */
@Component
public class AuthFailureLimiter {

    public enum Reason {
        MISSING("missing"), UNKNOWN_KEY("unknown_key");

        final String tag;

        Reason(String tag) {
            this.tag = tag;
        }
    }

    private final FailureBuckets buckets;
    private final Map<Reason, Counter> failed = new EnumMap<>(Reason.class);
    private final Counter throttled;

    @Autowired
    public AuthFailureLimiter(AuthFailureLimitProperties props, MeterRegistry registry) {
        this(props, registry, System::nanoTime);
    }

    AuthFailureLimiter(AuthFailureLimitProperties props, MeterRegistry registry, LongSupplier nanoTime) {
        this.buckets = new FailureBuckets("Failed API key authentications", props.enabled(), props.requestsPerSecond(),
                props.burst(), props.maxTrackedAddresses(), props.knownKeyTtl(), nanoTime);
        // Registered at 0 from the start, so the dashboard and the alert have a series before the first failure.
        for (Reason r : Reason.values()) {
            failed.put(r, Counter.builder("api.auth.failed").tag("reason", r.tag)
                    .description("Payment API requests with no API key, or one that matches no merchant").register(registry));
        }
        throttled = Counter.builder("api.auth.throttled")
                .description("Payment API requests refused (429) because their address failed authentication too often")
                .register(registry);
    }

    /** Zero if the address may try; otherwise how long until it may. Counts a refusal as throttled. */
    public Duration blockedFor(String address) {
        Duration wait = buckets.waitFor(address);
        if (!wait.isZero()) {
            throttled.increment();
        }
        return wait;
    }

    public void recordFailure(String address, Reason reason) {
        failed.get(reason).increment();
        buckets.recordFailure(address);
    }

    /** A key that just authenticated: let it through even from a limited address for a while. */
    public void rememberKey(String keyHash) {
        buckets.remember(keyHash);
    }

    public boolean isKnownKey(String keyHash) {
        return buckets.isKnown(keyHash);
    }

    int trackedAddresses() {
        return buckets.trackedAddresses();
    }
}
