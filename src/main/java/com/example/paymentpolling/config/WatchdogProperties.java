package com.example.paymentpolling.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The dead man's switch for alerting: Alertmanager sends the always-firing {@code Watchdog} alert to the app every
 * minute; when it stops, Prometheus or Alertmanager (or the path between them and the app) is down, so no other alert
 * would reach anyone either, and the app emails on-call itself.
 *
 * @param silentAfter   no heartbeat for this long: on-call is emailed (above Alertmanager's 1 min repeat, with margin)
 * @param checkInterval how often the heartbeat is checked
 * @param email         who is told (the address of the critical "page" receiver, or a pager's email integration)
 */
@ConfigurationProperties("demo.watchdog")
public record WatchdogProperties(Duration silentAfter, Duration checkInterval, String email) {

    private static final String P = "demo.watchdog.";

    public WatchdogProperties {
        ConfigRules.positive(P + "check-interval", checkInterval);
        ConfigRules.required(P + "silent-after", silentAfter);
        ConfigRules.longerThan(P + "silent-after", silentAfter, P + "check-interval", checkInterval,
                "a silence must be noticed by at least one check");
        if (email == null || !email.contains("@")) {
            throw new IllegalArgumentException(P + "email (" + email + ") must be an email address: whoever is told "
                    + "when alerts stop getting through");
        }
    }
}
