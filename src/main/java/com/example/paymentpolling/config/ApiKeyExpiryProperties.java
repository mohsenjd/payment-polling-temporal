package com.example.paymentpolling.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Automatic revocation of API keys nobody uses. A key that has not authenticated for this long (or, if it never
 * did, was created this long ago) is revoked, audited as {@code system}. A merchant's last working key is never
 * revoked this way: that would lock out a merchant that is merely quiet.
 *
 * @param unusedAfter   zero: off. At least a day otherwise ({@code last_used_at} is only kept to the minute, and a
 *                      shorter limit would revoke keys of merchants that simply had a quiet weekend)
 * @param checkInterval how often keys are checked
 */
@ConfigurationProperties("demo.api-key-expiry")
public record ApiKeyExpiryProperties(Duration unusedAfter, Duration checkInterval) {

    private static final String P = "demo.api-key-expiry.";

    public ApiKeyExpiryProperties {
        ConfigRules.positive(P + "check-interval", checkInterval);
        if (unusedAfter == null) {
            throw new IllegalArgumentException(P + "unused-after is required (0 turns it off)");
        }
        if ( unusedAfter.isNegative()
                || (!unusedAfter.isZero() && unusedAfter.compareTo(Duration.ofDays(1)) < 0)) {
            throw new IllegalArgumentException(P + "unused-after (" + ConfigRules.fmt(unusedAfter) + ") must be 0 (off) or at least 1 "
                    + "day: a shorter limit would revoke the keys of merchants that are only quiet for a weekend");
        }
    }

    public boolean enabled() {
        return !unusedAfter.isZero();
    }
}
