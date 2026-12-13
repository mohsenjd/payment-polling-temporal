package com.example.paymentpolling.settlement;

import com.example.paymentpolling.config.SettlementProperties;
import java.time.LocalDate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Starts the settlement run of every finished UTC day (yesterday and up to {@code catch-up-days} back) that hasn't
 * been reconciled in full: never run, still failing, or only run while the day was still going. A sweep, like the reconciliation one: every instance runs it, the workflow id
 * {@code settlement-<date>} lets only one run per day at a time, and a day that failed or was missed while the app
 * was down is simply picked up next time.
 */
@Component
public class SettlementSweeper {

    private static final Logger log = LoggerFactory.getLogger(SettlementSweeper.class);

    private final SettlementService service;
    private final SettlementStore store;
    private final SettlementProperties props;

    public SettlementSweeper(SettlementService service, SettlementStore store, SettlementProperties props) {
        this.service = service;
        this.store = store;
        this.props = props;
    }

    @Scheduled(initialDelayString = "${demo.settlement.sweep-interval}", fixedDelayString = "${demo.settlement.sweep-interval}")
    public void startMissing() {
        if (!props.dailyRun()) {
            return;
        }
        LocalDate today = service.today();
        for (int back = props.catchUpDays(); back >= 1; back--) {
            LocalDate day = today.minusDays(back);
            try {
                if (!store.reconciled(day) && service.start(day)) { // a run already going: start() says no
                    log.info("Reconciling settlement report for {}", day);
                }
            } catch (RuntimeException e) {
                log.warn("Cannot start the settlement run for {} now: {}", day, e.getMessage());
                return; // Temporal is probably down; try again next sweep
            }
        }
    }
}
