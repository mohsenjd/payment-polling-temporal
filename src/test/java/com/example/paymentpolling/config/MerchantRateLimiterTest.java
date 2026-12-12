package com.example.paymentpolling.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The token bucket on a fake clock. */
class MerchantRateLimiterTest {

    private final AtomicLong now = new AtomicLong(0);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private MerchantRateLimiter limiter(RateLimitProperties props) {
        return new MerchantRateLimiter(props, registry, now::get, Optional.empty());
    }

    private void advance(Duration d) {
        now.addAndGet(d.toNanos());
    }

    @Test
    void allowsABurstThenTheSustainedRate() {
        var limiter = limiter(new RateLimitProperties(true, 2, 3, Map.of()));

        for (int i = 0; i < 3; i++) {
            assertThat(limiter.tryAcquire("m_a").allowed()).isTrue();
        }
        var refused = limiter.tryAcquire("m_a");
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.retryAfter()).isEqualTo(Duration.ofMillis(500)); // 2 per second: one token every 500 ms

        advance(Duration.ofMillis(499));
        assertThat(limiter.tryAcquire("m_a").allowed()).isFalse();
        advance(Duration.ofMillis(1));
        assertThat(limiter.tryAcquire("m_a").allowed()).isTrue();
        assertThat(limiter.tryAcquire("m_a").allowed()).isFalse(); // refusals didn't use up tokens, nor earn any
        assertThat(registry.counter("api.rate.limited", "merchant", "m_a").count()).isEqualTo(3);
    }

    @Test
    void anIdleMerchantRefillsOnlyUpToItsBurst() {
        var limiter = limiter(new RateLimitProperties(true, 10, 5, Map.of()));
        advance(Duration.ofHours(1));

        int allowed = 0;
        while (limiter.tryAcquire("m_a").allowed()) {
            allowed++;
        }
        assertThat(allowed).isEqualTo(5);
    }

    @Test
    void merchantsHaveSeparateBucketsAndOverrides() {
        var limiter = limiter(new RateLimitProperties(true, 1, 1, Map.of("m_big", new RateLimitProperties.Limit(100, 4))));

        assertThat(limiter.tryAcquire("m_a").allowed()).isTrue();
        assertThat(limiter.tryAcquire("m_a").allowed()).isFalse();
        assertThat(limiter.tryAcquire("m_b").allowed()).isTrue(); // m_a's traffic doesn't use m_b's tokens
        for (int i = 0; i < 4; i++) {
            assertThat(limiter.tryAcquire("m_big").allowed()).isTrue();
        }
        var refused = limiter.tryAcquire("m_big");
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.limit().burst()).isEqualTo(4);
        assertThat(refused.retryAfter()).isEqualTo(Duration.ofMillis(10));
    }

    @Test
    void disabledAllowsEverything() {
        var limiter = limiter(new RateLimitProperties(false, 1, 1, Map.of()));
        for (int i = 0; i < 100; i++) {
            assertThat(limiter.tryAcquire("m_a").allowed()).isTrue();
        }
    }
}
