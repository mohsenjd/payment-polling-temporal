package com.example.paymentpolling.refund;

import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Like {@code PendingPaymentStarter}: (re)starts the workflow of refunds that were saved but never sent to the
 * provider, e.g. because Temporal was briefly unreachable. Idempotent by workflow ID.
 */
@Component
public class PendingRefundStarter {

    private static final Logger log = LoggerFactory.getLogger(PendingRefundStarter.class);

    private final RefundRepository refunds;
    private final RefundService service;
    private final Duration grace;

    public PendingRefundStarter(RefundRepository refunds, RefundService service,
                                @Value("${demo.starter.grace:30s}") Duration grace) {
        this.refunds = refunds;
        this.service = service;
        this.grace = grace;
    }

    @Scheduled(fixedDelayString = "${demo.starter.interval:30s}")
    public void startMissingWorkflows() {
        for (Refund r : refunds.findTop100ByStatusAndPspReferenceIsNullAndCreatedAtBeforeOrderByCreatedAt(
                RefundStatus.PENDING, Instant.now().minus(grace))) {
            try {
                if (service.startWorkflow(r)) {
                    log.warn("Recovered refund {}: its workflow had not been started", r.getId());
                }
            } catch (RuntimeException e) {
                log.warn("Still cannot start refund workflow for {}: {}", r.getId(), e.getMessage());
                return;
            }
        }
    }
}
