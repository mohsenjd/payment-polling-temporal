package com.example.paymentpolling.workflow;

import com.example.paymentpolling.settlement.SettlementMatcher;
import com.example.paymentpolling.settlement.SettlementStore;
import io.temporal.spring.boot.ActivityImpl;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ActivityImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class SettlementActivitiesImpl implements SettlementActivities {

    private final SettlementStore store;
    private final SettlementMatcher matcher;
    private final TransactionTemplate tx;

    public SettlementActivitiesImpl(SettlementStore store, SettlementMatcher matcher, TransactionTemplate tx) {
        this.store = store;
        this.matcher = matcher;
        this.tx = tx;
    }

    @Override
    public void startRun(String date, String runId) {
        store.startRun(LocalDate.parse(date), UUID.fromString(runId));
    }

    /** One transaction: a retry after a failure starts from a clean slate rather than half a match. */
    @Override
    public SettlementResult match(String date, String runId) {
        return tx.execute(s -> matcher.match(LocalDate.parse(date), UUID.fromString(runId)));
    }

    @Override
    public void finishRun(String date, String runId, SettlementResult result) {
        store.finishRun(LocalDate.parse(date), UUID.fromString(runId), result);
    }
}
