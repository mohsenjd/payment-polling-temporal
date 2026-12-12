package com.example.paymentpolling.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.paymentpolling.config.AuthFailureLimiter.Reason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Failed authentications per address, on a fake clock. */
class AuthFailureLimiterTest {

    private final AtomicLong now = new AtomicLong(0);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private AuthFailureLimiter limiter(double perSecond, int burst, int maxAddresses) {
        return new AuthFailureLimiter(new AuthFailureLimitProperties(true, perSecond, burst, maxAddresses,
                Duration.ofMinutes(10), List.of()), registry, now::get);
    }

    private void advance(Duration d) {
        now.addAndGet(d.toNanos());
    }

    @Test
    void anAddressIsLimitedAfterItsBurstOfFailuresAndRecovers() {
        var limiter = limiter(2, 3, 100);
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.blockedFor("203.0.113.7")).isZero();
            limiter.recordFailure("203.0.113.7", Reason.UNKNOWN_KEY);
        }
        assertThat(limiter.blockedFor("203.0.113.7")).isEqualTo(Duration.ofMillis(500)); // 2 per second
        assertThat(limiter.blockedFor("203.0.113.8")).isZero(); // another address is not affected

        advance(Duration.ofMillis(500));
        assertThat(limiter.blockedFor("203.0.113.7")).isZero();

        assertThat(registry.counter("api.auth.failed", "reason", "unknown_key").count()).isEqualTo(3);
        assertThat(registry.counter("api.auth.failed", "reason", "missing").count()).isZero(); // exported from the start
        assertThat(registry.counter("api.auth.throttled").count()).isEqualTo(1);
    }

    @Test
    void checksThatArentFailuresCostNothing() {
        var limiter = limiter(1, 2, 100);
        for (int i = 0; i < 50; i++) {
            assertThat(limiter.blockedFor("203.0.113.7")).isZero();
        }
        assertThat(limiter.trackedAddresses()).isZero();
    }

    @Test
    void addressesThatStoppedFailingAreForgottenWhenMemoryIsFull() {
        var limiter = limiter(1, 2, 3);
        limiter.recordFailure("10.0.0.1", Reason.MISSING);
        limiter.recordFailure("10.0.0.2", Reason.MISSING);
        limiter.recordFailure("10.0.0.3", Reason.MISSING);
        assertThat(limiter.trackedAddresses()).isEqualTo(3);

        advance(Duration.ofSeconds(1)); // all three are full again
        limiter.recordFailure("10.0.0.4", Reason.MISSING);
        assertThat(limiter.trackedAddresses()).isEqualTo(1);
    }

    @Test
    void whenEveryTrackedAddressIsStillFailingNewOnesGoUnlimitedButCounted() {
        var limiter = limiter(1, 1, 2);
        limiter.recordFailure("10.0.0.1", Reason.MISSING);
        limiter.recordFailure("10.0.0.2", Reason.MISSING);
        limiter.recordFailure("10.0.0.3", Reason.MISSING);
        limiter.recordFailure("10.0.0.3", Reason.MISSING);

        assertThat(limiter.trackedAddresses()).isEqualTo(2);
        assertThat(limiter.blockedFor("10.0.0.3")).isZero();
        assertThat(limiter.blockedFor("10.0.0.1")).isPositive();
        assertThat(registry.counter("api.auth.failed", "reason", "missing").count()).isEqualTo(4);
    }

    @Test
    void aKeyThatWorkedIsKnownForItsTtl() {
        var limiter = limiter(1, 1, 100);
        limiter.rememberKey("hash-a");
        assertThat(limiter.isKnownKey("hash-a")).isTrue();
        assertThat(limiter.isKnownKey("hash-b")).isFalse();

        advance(Duration.ofMinutes(10));
        assertThat(limiter.isKnownKey("hash-a")).isFalse();
    }

    @Test
    void disabledLimitsNothingButStillCounts() {
        var limiter = new AuthFailureLimiter(new AuthFailureLimitProperties(false, 1, 1, 100, null, null), registry, now::get);
        for (int i = 0; i < 10; i++) {
            limiter.recordFailure("203.0.113.7", Reason.UNKNOWN_KEY);
        }
        assertThat(limiter.blockedFor("203.0.113.7")).isZero();
        assertThat(registry.counter("api.auth.failed", "reason", "unknown_key").count()).isEqualTo(10);
    }
}
