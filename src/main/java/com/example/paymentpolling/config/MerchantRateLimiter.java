package com.example.paymentpolling.config;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * One token bucket per merchant, in this app's memory. Each request takes a token; tokens come back at the
 * merchant's rate, up to its burst. So a merchant may send {@code burst} requests at once, then
 * {@code requestsPerSecond} on average.
 *
 * <p>Per app instance: with N instances behind a load balancer a merchant gets up to N times the limit. A shared
 * limit needs a shared store (Redis) or the API gateway; see the README's production notes.
 */
@Component
public class MerchantRateLimiter {

    private final RateLimitProperties props;
    private final MeterRegistry registry;
    private final LongSupplier nanoTime;
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    private final Optional<JdbcClient> jdbc;

    @Autowired
    public MerchantRateLimiter(RateLimitProperties props, MeterRegistry registry, JdbcClient jdbc) {
        this(props, registry, System::nanoTime, Optional.of(jdbc));
    }

    MerchantRateLimiter(RateLimitProperties props, MeterRegistry registry, LongSupplier nanoTime, Optional<JdbcClient> jdbc) {
        this.jdbc = jdbc;
        this.props = props;
        this.registry = registry;
        this.nanoTime = nanoTime;
    }

    /**
     * Exports the counter as 0 for every merchant from startup, so the dashboard and the alert see a series before
     * the first refusal. (A merchant added later appears on its first one.)
     */
    @EventListener(ApplicationReadyEvent.class)
    void registerCountersAtZero() {
        jdbc.ifPresent(j -> j.sql("select id from merchants").query(String.class).list()
                .forEach(id -> registry.counter("api.rate.limited", "merchant", id)));
    }

    /** @param retryAfter zero if allowed; otherwise how long until the next request would be */
    public record Decision(boolean allowed, Duration retryAfter, RateLimitProperties.Limit limit) {
    }

    public Decision tryAcquire(String merchantId) {
        if (!props.enabled()) {
            return new Decision(true, Duration.ZERO, null);
        }
        var limit = props.limitFor(merchantId);
        TokenBucket bucket = buckets.computeIfAbsent(merchantId,
                id -> new TokenBucket(limit.requestsPerSecond(), limit.burst(), nanoTime.getAsLong()));
        long waitNanos = bucket.take(nanoTime.getAsLong());
        if (waitNanos > 0) {
            registry.counter("api.rate.limited", "merchant", merchantId).increment();
        }
        return new Decision(waitNanos == 0, Duration.ofNanos(waitNanos), limit);
    }
}
