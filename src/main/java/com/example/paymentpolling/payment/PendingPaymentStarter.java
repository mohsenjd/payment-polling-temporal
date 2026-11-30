package com.example.paymentpolling.payment;

import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Safety net for the one gap left after moving provider submission into the workflow: the payment row
 * was saved but the workflow could not be started (e.g. Temporal was briefly unreachable).
 *
 * <p>Periodically finds PENDING payments that still have no provider reference after a grace period and
 * (re)starts their workflow. Starting is idempotent by workflow ID, so payments whose workflow is
 * already running (e.g. still retrying submission while the provider is down) are left alone.
 */
@Component
public class PendingPaymentStarter {

    private static final Logger log = LoggerFactory.getLogger(PendingPaymentStarter.class);

    private final PaymentRepository payments;
    private final PaymentService service;
    private final Duration grace;

    public PendingPaymentStarter(PaymentRepository payments, PaymentService service,
                                 @Value("${demo.starter.grace:30s}") Duration grace) {
        this.payments = payments;
        this.service = service;
        this.grace = grace;
    }

    @Scheduled(fixedDelayString = "${demo.starter.interval:30s}")
    public void startMissingWorkflows() {
        var candidates = payments.findTop100ByStatusAndPspReferenceIsNullAndCreatedAtBeforeOrderByCreatedAt(
                PaymentStatus.PENDING, Instant.now().minus(grace));
        for (Payment p : candidates) {
            try {
                if (service.startTracking(p)) {
                    log.warn("Recovered payment {}: its workflow had not been started", p.getId());
                }
            } catch (RuntimeException e) {
                log.warn("Still cannot start workflow for {}: {}", p.getId(), e.getMessage());
                return; // Temporal is probably down; try the whole batch again next round
            }
        }
    }
}
