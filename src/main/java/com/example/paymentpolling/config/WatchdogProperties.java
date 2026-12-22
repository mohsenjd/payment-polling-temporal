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
 * @param externalPingUrl optional: an outside dead man's switch (Healthchecks.io, a pager's heartbeat URL) that every
 *                      heartbeat is forwarded to, so someone is told even when the app and its mail are down too;
 *                      empty: off. https only (the URL is the secret), except for localhost
 */
@ConfigurationProperties("demo.watchdog")
public record WatchdogProperties(Duration silentAfter, Duration checkInterval, String email,
                                String externalPingUrl) {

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
        if (externalPingUrl != null && !externalPingUrl.isBlank()) {
            java.net.URI uri;
            try {
                uri = java.net.URI.create(externalPingUrl.trim());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(P + "external-ping-url is not a valid URL");
            }
            boolean local = "http".equals(uri.getScheme()) && ("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
            if (!"https".equals(uri.getScheme()) && !local) {
                throw new IllegalArgumentException(P + "external-ping-url must be an https URL (it is the secret that "
                        + "identifies this app to the outside service); plain http only for localhost");
            }
        }
    }
}
