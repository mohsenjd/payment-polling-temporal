package com.example.paymentpolling.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.paymentpolling.workflow.CallTimeouts;
import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * The settings binding as at startup, from the real application.yml with one value changed: a value that can't work
 * stops the app, and the message names the setting, its value and why.
 */
class ConfigRulesTest {

    @Configuration
    @EnableConfigurationProperties({NotificationProperties.class, PollingProperties.class, ReconciliationProperties.class,
            SettlementProperties.class, WebhookDeliveryProperties.class, WebhookHealthProperties.class,
            WatchdogProperties.class, ApiKeyExpiryProperties.class})
    static class Props {
    }

    private final ApplicationContextRunner app = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Props.class);

    @Test
    void theShippedSettingsPass() {
        app.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(NotificationProperties.class).maxInterval()).isEqualTo(Duration.ofMinutes(10));
        });
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource(delimiter = '|', value = {
            "demo.notifications.max-interval | 1s  | demo.notifications.max-interval (1s) must not be below the first retry's wait (2s): Temporal refuses",
            "demo.notifications.retry-window | 1s  | demo.notifications.retry-window (1s) must not be below the first retry's wait (2s)",
            "demo.notifications.retry-window | 0s  | demo.notifications.retry-window (0s) must be greater than 0",
            "demo.polling.max-interval       | 1s  | demo.polling.max-interval (1s) must not be below demo.polling.initial-interval (2s)",
            "demo.polling.backoff-coefficient| 0.5 | demo.polling.backoff-coefficient (0.5) must be at least 1.0",
            "demo.polling.timeout            | 2s  | demo.polling.timeout (2s) must be longer than demo.polling.initial-interval (2s): every payment would expire",
            "demo.polling.polls-before-continue-as-new | 0 | demo.polling.polls-before-continue-as-new (0) must be at least 1",
            "demo.polling.unknown-reference-limit | 0 | demo.polling.unknown-reference-limit (0) must be at least 1",
            "demo.polling.psp-max-requests-per-second | 0 | demo.polling.psp-max-requests-per-second (0.0) must be greater than 0",
            "demo.polling.bulk.page-size     | 0   | demo.polling.bulk.page-size (0) must be between 1 and 1000",
            "demo.polling.bulk.sync-interval | 0s  | demo.polling.bulk.sync-interval (0s) must be greater than 0",
            "demo.polling.bulk.fallback.max-interval | 10s | demo.polling.bulk.fallback.max-interval (10s) must not be below demo.polling.bulk.fallback.initial-interval (30s)",
            "demo.reconciliation.max-interval | 10s | demo.reconciliation.max-interval (10s) must not be below demo.reconciliation.initial-interval (30s)",
            "demo.reconciliation.window      | 30s | demo.reconciliation.window (30s) must be longer than demo.reconciliation.initial-interval (30s)",
            "demo.reconciliation.sweep-interval | 0s | demo.reconciliation.sweep-interval (0s) must be greater than 0",
            "demo.settlement.sweep-interval  | 0s  | demo.settlement.sweep-interval (0s) must be greater than 0",
            "demo.settlement.catch-up-days   | 0   | demo.settlement.catch-up-days (0) must be between 1 and 366",
            "demo.settlement.page-size       | 5000 | demo.settlement.page-size (5000) must be between 1 and 1000",
            "demo.webhook-deliveries.retention | 0s | demo.webhook-deliveries.retention (0s) must be greater than 0",
            "demo.webhook-deliveries.on-demand-sends-per-minute | 0 | demo.webhook-deliveries.on-demand-sends-per-minute (0) must be between 1 and 600",
            "demo.webhook-deliveries.on-demand-burst | 0 | demo.webhook-deliveries.on-demand-burst (0) must be between 1 and 100",
            "demo.watchdog.check-interval | 0s | demo.watchdog.check-interval (0s) must be greater than 0",
            "demo.watchdog.silent-after | 30s | demo.watchdog.silent-after (30s) must be longer than demo.watchdog.check-interval (30s): a silence must be noticed",
            "demo.watchdog.email | nobody | demo.watchdog.email (nobody) must be an email address",
            "demo.watchdog.external-ping-url | http://hc.example.com/abc | demo.watchdog.external-ping-url must be an https URL",
            "demo.api-key-expiry.unused-after | 2h | demo.api-key-expiry.unused-after (2h) must be 0 (off) or at least 1 day",
            "demo.api-key-expiry.check-interval | 0s | demo.api-key-expiry.check-interval (0s) must be greater than 0",
            "demo.webhook-health.warn-after | 0s | demo.webhook-health.warn-after (0s) must be greater than 0",
            "demo.webhook-health.second-warning-after | 30m | demo.webhook-health.second-warning-after (30m) must be longer than demo.webhook-health.warn-after (1h)",
            "demo.webhook-health.pause-after | 12h | demo.webhook-health.pause-after (12h) must be longer than demo.webhook-health.second-warning-after (24h)",
            "demo.webhook-health.min-failures | 0 | demo.webhook-health.min-failures (0) must be between 1 and 1000",
    })
    void aSettingThatCantWorkStopsStartup(String property, String value, String message) {
        app.withPropertyValues(property + "=" + value).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(rootCause(ctx.getStartupFailure()).getMessage()).startsWith(message);
        });
    }

    @Test
    void httpClientsMustGiveUpBeforeTheirActivity() {
        assertThatThrownBy(() -> CallTimeouts.check(Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(15)))
                .hasMessageContaining("must be below the activity timeout");
        CallTimeouts.check(CallTimeouts.CONNECT, CallTimeouts.READ, CallTimeouts.ACTIVITY); // the real ones pass
    }

    private static Throwable rootCause(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t;
    }
}
