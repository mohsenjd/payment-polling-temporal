package com.example.paymentpolling.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger log = LoggerFactory.getLogger(AuthFailureLimiter.class);
    private static final long WARN_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

    private final AuthFailureLimitProperties props;
    private final LongSupplier nanoTime;
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final Map<String, Long> knownKeys = new ConcurrentHashMap<>(); // key hash → expiry (nanos)
    private final Map<Reason, Counter> failed = new java.util.EnumMap<>(Reason.class);
    private final Counter throttled;
    private final AtomicLong lastFullWarning = new AtomicLong(Long.MIN_VALUE);

    @Autowired
    public AuthFailureLimiter(AuthFailureLimitProperties props, MeterRegistry registry) {
        this(props, registry, System::nanoTime);
    }

    AuthFailureLimiter(AuthFailureLimitProperties props, MeterRegistry registry, LongSupplier nanoTime) {
        this.props = props;
        this.nanoTime = nanoTime;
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
        if (!props.enabled()) {
            return Duration.ZERO;
        }
        TokenBucket bucket = buckets.get(address);
        long wait = bucket == null ? 0 : bucket.waitNanos(nanoTime.getAsLong());
        if (wait > 0) {
            throttled.increment();
        }
        return Duration.ofNanos(wait);
    }

    public void recordFailure(String address, Reason reason) {
        failed.get(reason).increment();
        if (!props.enabled()) {
            return;
        }
        long now = nanoTime.getAsLong();
        TokenBucket bucket = buckets.get(address);
        if (bucket == null) {
            if (buckets.size() >= props.maxTrackedAddresses()) {
                buckets.values().removeIf(b -> b.isFull(now)); // stopped failing: same as never seen
            }
            if (buckets.size() >= props.maxTrackedAddresses()) {
                warnFull(now);
                return;
            }
            bucket = buckets.computeIfAbsent(address, a -> new TokenBucket(props.requestsPerSecond(), props.burst(), now));
        }
        bucket.take(now);
    }

    /** A key that just authenticated: let it through even from a limited address for a while. */
    public void rememberKey(String keyHash) {
        long now = nanoTime.getAsLong();
        long expiry = now + props.knownKeyTtl().toNanos();
        if (!knownKeys.containsKey(keyHash) && knownKeys.size() >= props.maxTrackedAddresses()) {
            knownKeys.values().removeIf(e -> e - now <= 0);
            if (knownKeys.size() >= props.maxTrackedAddresses()) {
                return;
            }
        }
        knownKeys.put(keyHash, expiry);
    }

    public boolean isKnownKey(String keyHash) {
        Long expiry = knownKeys.get(keyHash);
        return expiry != null && expiry - nanoTime.getAsLong() > 0;
    }

    int trackedAddresses() {
        return buckets.size();
    }

    private void warnFull(long now) {
        long last = lastFullWarning.get();
        if ((last == Long.MIN_VALUE || now - last >= WARN_EVERY_NANOS) && lastFullWarning.compareAndSet(last, now)) {
            log.warn("Failed authentications from more than {} addresses at once: new addresses are not limited until "
                    + "some stop failing (demo.auth-failure-limit.max-tracked-addresses)", props.maxTrackedAddresses());
        }
    }
}
