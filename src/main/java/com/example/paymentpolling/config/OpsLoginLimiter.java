package com.example.paymentpolling.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Wrong ops passwords per client address (see {@link OpsLoginLimitProperties}). There is no per-username lockout
 * on purpose: anyone could then lock the real ops account out by guessing wrong as "ops".
 *
 * <p>Credentials that worked recently are remembered so they still get in from a limited address. Only an HMAC of
 * them is kept, under a random key made at startup, so not even a heap dump holds anything reusable elsewhere.
 */
@Component
public class OpsLoginLimiter {

    static final String OTHER_USER = "other";
    private static final Logger log = LoggerFactory.getLogger(OpsLoginLimiter.class);

    private final FailureBuckets buckets;
    private final Map<String, Counter> failedByUser;
    private final Counter throttled;
    private final SecretKeySpec hmacKey;

    @Autowired
    public OpsLoginLimiter(OpsLoginLimitProperties props, SecurityProperties accounts, MeterRegistry registry) {
        this(props, accounts, registry, System::nanoTime);
    }

    OpsLoginLimiter(OpsLoginLimitProperties props, SecurityProperties accounts, MeterRegistry registry, LongSupplier nanoTime) {
        this.buckets = new FailureBuckets("Failed ops logins", props.enabled(), props.perSecond(), props.burst(),
                props.maxTrackedAddresses(), props.knownTtl(), nanoTime);
        // One series per configured account plus "other", so made-up usernames can't create endless series.
        var counters = new java.util.HashMap<String, Counter>();
        for (String user : new String[] {accounts.ops().username(), accounts.metrics().username(), OTHER_USER}) {
            counters.put(user, Counter.builder("ops.login.failed").tag("username", user)
                    .description("HTTP Basic requests with a wrong username or password").register(registry));
        }
        this.failedByUser = Map.copyOf(counters);
        this.throttled = Counter.builder("ops.login.throttled")
                .description("HTTP Basic requests refused (429) because their address sent too many wrong passwords")
                .register(registry);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        this.hmacKey = new SecretKeySpec(key, "HmacSHA256");
    }

    /**
     * Zero if a Basic request with these credentials may be checked; otherwise how long the address must wait.
     * Credentials that worked recently are never held up.
     */
    public Duration blockedFor(String address, String credentials) {
        if (buckets.isKnown(hash(credentials))) {
            return Duration.ZERO;
        }
        Duration wait = buckets.waitFor(address);
        if (!wait.isZero()) {
            throttled.increment();
        }
        return wait;
    }

    public void recordFailure(String address, String username) {
        String tag = failedByUser.containsKey(username) ? username : OTHER_USER;
        failedByUser.get(tag).increment();
        buckets.recordFailure(address);
        log.warn("Wrong ops password for user '{}' from {}", printable(username), address);
    }

    public void recordSuccess(String credentials) {
        buckets.remember(hash(credentials));
    }

    private String hash(String credentials) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(hmacKey);
            return HexFormat.of().formatHex(mac.doFinal(credentials.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Usernames come from the caller: keep log lines one line long and readable. */
    static String printable(String s) {
        if (s == null) {
            return "";
        }
        String clean = s.replaceAll("\\p{Cntrl}", "?");
        return clean.length() > 64 ? clean.substring(0, 64) + "…" : clean;
    }
}
