package com.example.paymentpolling.metrics;

import com.example.paymentpolling.deadletter.DeadLetterRepository;
import com.example.paymentpolling.deadletter.DeadLetterStatus;
import com.example.paymentpolling.deadletter.NotificationChannel;
import com.example.paymentpolling.payment.PaymentRepository;
import com.example.paymentpolling.payment.PaymentStatus;
import com.example.paymentpolling.reconciliation.ReconciliationRepository;
import com.example.paymentpolling.reconciliation.ReconciliationStatus;
import com.example.paymentpolling.refund.RefundRepository;
import com.example.paymentpolling.refund.RefundStatus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * Business metrics, exposed at /actuator/prometheus next to Temporal SDK metrics ({@code temporal_*})
 * and HTTP client metrics for provider/merchant calls ({@code http_client_requests_*}).
 *
 * <p>Recorded from activities and application code only, never from workflow code: workflow code
 * re-runs on replay, so counting there would double-count.
 */
@Component
public class PaymentMetrics {

    private final MeterRegistry registry;

    public PaymentMetrics(MeterRegistry registry, PaymentRepository payments, DeadLetterRepository deadLetters,
                          ReconciliationRepository reconciliations, RefundRepository refunds) {
        this.registry = registry;

        Gauge.builder("refunds.pending", refunds, r -> r.countByStatus(RefundStatus.PENDING))
                .description("Refunds sent to (or waiting to be sent to) the provider, not settled yet")
                .register(registry);
        Gauge.builder("refunds.pending.oldest.age", refunds, r -> {
                    Instant oldest = r.oldestPendingCreatedAt();
                    return oldest == null ? 0 : Duration.between(oldest, Instant.now()).toMillis() / 1000.0;
                })
                .baseUnit("seconds")
                .description("Age of the oldest pending refund; refunds have no deadline, so this is what shows one is stuck")
                .register(registry);

        Gauge.builder("reconciliations.needing.action", reconciliations, r -> r.countByStatus(ReconciliationStatus.NEEDS_ACTION))
                .description("Expired payments the provider settled late, or still has no final status for: need a person")
                .register(registry);

        Gauge.builder("payments.pending", payments, r -> r.countByStatus(PaymentStatus.PENDING))
                .description("Payments waiting for a final status from the provider")
                .register(registry);
        Gauge.builder("payments.pending.oldest.age", payments, r -> {
                    Instant oldest = r.oldestPendingCreatedAt();
                    return oldest == null ? 0 : Duration.between(oldest, Instant.now()).toMillis() / 1000.0;
                })
                .baseUnit("seconds")
                .description("Age of the oldest pending payment; growth means tracking is stuck")
                .register(registry);
        for (NotificationChannel channel : NotificationChannel.values()) {
            Gauge.builder("dead.letters.open", deadLetters, r -> r.countByStatusAndChannel(DeadLetterStatus.OPEN, channel))
                    .tag("channel", channel.name())
                    .description("Notifications that gave up and need a replay or manual resolution")
                    .register(registry);
        }
        registerCountersAtZero();
    }

    /**
     * Counters normally appear on first increment. Registering every series up front means they are
     * exported as 0 from startup, so rate()/increase() alerts work before the first event happens.
     */
    private void registerCountersAtZero() {
        registry.counter("payments.accepted");
        for (PaymentStatus status : PaymentStatus.values()) {
            if (status.isFinal()) {
                registry.counter("payments.finalized", "status", status.name());
            }
        }
        for (NotificationChannel channel : NotificationChannel.values()) {
            registry.counter("dead.letters.recorded", "channel", channel.name());
            for (String outcome : channel == NotificationChannel.MERCHANT_WEBHOOK
                    ? new String[] {"sent", "failed", "held"} : new String[] {"sent", "failed"}) {
                registry.counter("notifications.attempts", "channel", channel.name(), "outcome", outcome);
            }
        }
        for (String outcome : new String[] {"delivered", "failed"}) {
            registry.counter("dead.letters.replays", "outcome", outcome);
        }
        for (ReconciliationStatus status : ReconciliationStatus.values()) {
            if (status != ReconciliationStatus.CHECKING && status != ReconciliationStatus.REFUNDING) { // not outcomes
                registry.counter("reconciliation.outcomes", "outcome", status.name());
            }
        }
        registry.counter("refunds.requested");
        for (RefundStatus status : RefundStatus.values()) {
            if (status.isFinal()) {
                registry.counter("refunds.finalized", "status", status.name());
                refundTimer(status); // so the dashboard's histogram query has series before the first refund settles
            }
        }
        registry.counter("psp.sync.pages");
        registry.counter("psp.sync.changes");
        registry.counter("psp.sync.signalled");
    }

    /**
     * Payments accepted by the API. (Not "payments.created": the Prometheus client reserves the
     * {@code _created} suffix for OpenMetrics creation timestamps and would publish it as {@code payments_total}.)
     */
    public void paymentCreated() {
        registry.counter("payments.accepted").increment();
    }

    public void refundRequested() {
        registry.counter("refunds.requested").increment();
    }

    public void refundFinalized(RefundStatus status, Duration timeToFinal) {
        registry.counter("refunds.finalized", "status", status.name()).increment();
        refundTimer(status).record(timeToFinal);
    }

    private Timer refundTimer(RefundStatus status) {
        return Timer.builder("refund.time.to.final")
                .description("From refund request to the provider's final answer")
                .tag("status", status.name())
                .publishPercentileHistogram()
                .register(registry);
    }

    public void paymentFinalized(PaymentStatus status, Duration timeToFinal) {
        registry.counter("payments.finalized", "status", status.name()).increment();
        Timer.builder("payment.time.to.final")
                .description("From payment creation to final status")
                .tag("status", status.name())
                .publishPercentileHistogram()
                .register(registry)
                .record(timeToFinal);
    }

    /**
     * One delivery attempt. outcome = sent | failed (a failed attempt is retried until the retry window ends) | held
     * (a webhook not sent because the merchant's endpoint is paused; sent once it is resumed).
     */
    public void notificationAttempt(NotificationChannel channel, String outcome) {
        registry.counter("notifications.attempts", "channel", channel.name(), "outcome", outcome).increment();
    }

    public void deadLetterCreated(NotificationChannel channel) {
        registry.counter("dead.letters.recorded", "channel", channel.name()).increment();
    }

    /** outcome = delivered | failed */
    public void deadLetterReplay(String outcome) {
        registry.counter("dead.letters.replays", "outcome", outcome).increment();
    }

    /** What reconciling an expired payment found, or what ops decided (ACCEPTED, RESOLVED). */
    public void reconciliationOutcome(ReconciliationStatus outcome) {
        registry.counter("reconciliation.outcomes", "outcome", outcome.name()).increment();
    }

    public void syncPage(int changes, int signalled) {
        registry.counter("psp.sync.pages").increment();
        registry.counter("psp.sync.changes").increment(changes);
        registry.counter("psp.sync.signalled").increment(signalled);
    }
}
