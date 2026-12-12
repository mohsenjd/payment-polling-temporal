package com.example.paymentpolling.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Wrong ops passwords per address, on a fake clock. */
class OpsLoginLimiterTest {

    private final AtomicLong now = new AtomicLong(0);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final SecurityProperties accounts = new SecurityProperties(
            new SecurityProperties.Account("ops", "{noop}x"), new SecurityProperties.Account("prometheus", "{noop}y"));

    private OpsLoginLimiter limiter() {
        return new OpsLoginLimiter(new OpsLoginLimitProperties(true, 3, Duration.ofSeconds(6), 100, Duration.ofMinutes(10)),
                accounts, registry, now::get);
    }

    @Test
    void anAddressWaitsAfterItsBurstThenGetsOneTryEveryRefill() {
        var limiter = limiter();
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.blockedFor("203.0.113.7", "guess" + i)).isZero();
            limiter.recordFailure("203.0.113.7", "ops");
        }
        assertThat(limiter.blockedFor("203.0.113.7", "guess")).isEqualTo(Duration.ofSeconds(6));
        assertThat(limiter.blockedFor("203.0.113.8", "guess")).isZero(); // other addresses aren't affected

        now.addAndGet(Duration.ofSeconds(6).toNanos());
        assertThat(limiter.blockedFor("203.0.113.7", "guess")).isZero();
        limiter.recordFailure("203.0.113.7", "ops");
        assertThat(limiter.blockedFor("203.0.113.7", "guess")).isPositive();
        assertThat(registry.counter("ops.login.throttled").count()).isEqualTo(2);
    }

    @Test
    void credentialsThatWorkedStillGetInFromALimitedAddress() {
        var limiter = limiter();
        limiter.recordSuccess("b3BzOnJpZ2h0"); // worked from somewhere
        for (int i = 0; i < 3; i++) {
            limiter.recordFailure("203.0.113.7", "ops");
        }
        assertThat(limiter.blockedFor("203.0.113.7", "b3BzOnJpZ2h0")).isZero();
        assertThat(limiter.blockedFor("203.0.113.7", "b3BzOndyb25n")).isPositive();

        now.addAndGet(Duration.ofMinutes(10).toNanos());
        for (int i = 0; i < 3; i++) {
            limiter.recordFailure("203.0.113.7", "ops");
        }
        assertThat(limiter.blockedFor("203.0.113.7", "b3BzOnJpZ2h0")).isPositive(); // remembered for 10 minutes only
    }

    @Test
    void madeUpUsernamesShareOneSeries() {
        var limiter = limiter();
        limiter.recordFailure("203.0.113.7", "ops");
        limiter.recordFailure("203.0.113.7", "prometheus");
        limiter.recordFailure("203.0.113.7", "admin");
        limiter.recordFailure("203.0.113.7", "root");

        assertThat(registry.counter("ops.login.failed", "username", "ops").count()).isEqualTo(1);
        assertThat(registry.counter("ops.login.failed", "username", "prometheus").count()).isEqualTo(1);
        assertThat(registry.counter("ops.login.failed", "username", "other").count()).isEqualTo(2);
        assertThat(registry.find("ops.login.failed").tag("username", "admin").counter()).isNull();
    }

    @Test
    void usernamesAreLoggedOnOneLine() {
        assertThat(OpsLoginLimiter.printable("ops\nFAKE LOG LINE")).isEqualTo("ops?FAKE LOG LINE");
        assertThat(OpsLoginLimiter.printable("x".repeat(100))).hasSize(65);
    }
}
