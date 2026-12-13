package com.example.paymentpolling.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param dailyRun      reconcile each finished UTC day automatically; off, a day runs only when ops ask
 * @param sweepInterval how often {@code SettlementSweeper} looks for finished days not reconciled yet
 * @param catchUpDays   how many finished days back it looks (covers the app being down for a while)
 * @param pageSize      report lines per provider call
 */
@ConfigurationProperties("demo.settlement")
public record SettlementProperties(boolean dailyRun, Duration sweepInterval, int catchUpDays, int pageSize) {

    private static final String P = "demo.settlement.";

    public SettlementProperties {
        ConfigRules.positive(P + "sweep-interval", sweepInterval);
        ConfigRules.between(P + "catch-up-days", catchUpDays, 1, 366);
        ConfigRules.between(P + "page-size", pageSize, 1, 1000);
    }
}
