package com.example.paymentpolling.config;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Failures per client address, in this app's memory: each failure takes a token from the address's bucket, and
 * while it is empty the address waits. Plus a list of credentials (hashes only) that worked recently, which callers
 * let through even from a waiting address, so one broken client doesn't lock out everyone sharing its address.
 *
 * <p>Memory is bounded: past {@code maxTrackedAddresses}, addresses that have stopped failing are forgotten first;
 * if all are still failing, new addresses go unlimited (callers still count them).
 */
final class FailureBuckets {

    private static final Logger log = LoggerFactory.getLogger(FailureBuckets.class);
    private static final long WARN_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

    private final String name;
    private final boolean enabled;
    private final double perSecond;
    private final int burst;
    private final int maxTracked;
    private final long knownTtlNanos;
    private final LongSupplier nanoTime;
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final Map<String, Long> known = new ConcurrentHashMap<>(); // credential hash → expiry (nanos)
    private final AtomicLong lastFullWarning = new AtomicLong(Long.MIN_VALUE);

    FailureBuckets(String name, boolean enabled, double perSecond, int burst, int maxTracked, Duration knownTtl,
                   LongSupplier nanoTime) {
        this.name = name;
        this.enabled = enabled;
        this.perSecond = perSecond;
        this.burst = burst;
        this.maxTracked = maxTracked;
        this.knownTtlNanos = knownTtl.toNanos();
        this.nanoTime = nanoTime;
    }

    /** Zero if the address may try; otherwise how long until it may. */
    Duration waitFor(String address) {
        if (!enabled) {
            return Duration.ZERO;
        }
        TokenBucket bucket = buckets.get(address);
        return Duration.ofNanos(bucket == null ? 0 : bucket.waitNanos(nanoTime.getAsLong()));
    }

    void recordFailure(String address) {
        if (!enabled) {
            return;
        }
        long now = nanoTime.getAsLong();
        TokenBucket bucket = buckets.get(address);
        if (bucket == null) {
            if (buckets.size() >= maxTracked) {
                buckets.values().removeIf(b -> b.isFull(now)); // stopped failing: same as never seen
            }
            if (buckets.size() >= maxTracked) {
                warnFull(now);
                return;
            }
            bucket = buckets.computeIfAbsent(address, a -> new TokenBucket(perSecond, burst, now));
        }
        bucket.take(now);
    }

    void remember(String credentialHash) {
        long now = nanoTime.getAsLong();
        if (!known.containsKey(credentialHash) && known.size() >= maxTracked) {
            known.values().removeIf(e -> e - now <= 0);
            if (known.size() >= maxTracked) {
                return;
            }
        }
        known.put(credentialHash, now + knownTtlNanos);
    }

    boolean isKnown(String credentialHash) {
        Long expiry = known.get(credentialHash);
        return expiry != null && expiry - nanoTime.getAsLong() > 0;
    }

    int trackedAddresses() {
        return buckets.size();
    }

    private void warnFull(long now) {
        long last = lastFullWarning.get();
        if ((last == Long.MIN_VALUE || now - last >= WARN_EVERY_NANOS) && lastFullWarning.compareAndSet(last, now)) {
            log.warn("{}: failures from more than {} addresses at once; new addresses are not limited until some stop failing",
                    name, maxTracked);
        }
    }
}
