package com.example.paymentpolling.workflow;

import com.example.paymentpolling.psp.PspClient;
import com.example.paymentpolling.psp.PspSettlementPage;
import com.example.paymentpolling.settlement.SettlementStore;
import io.temporal.spring.boot.ActivityImpl;
import java.time.LocalDate;
import org.springframework.stereotype.Component;

@Component
@ActivityImpl(taskQueues = TaskQueues.PSP_POLLING) // shares the provider rate limit with polling
public class SettlementReportActivitiesImpl implements SettlementReportActivities {

    private final PspClient psp;
    private final SettlementStore store;

    public SettlementReportActivitiesImpl(PspClient psp, SettlementStore store) {
        this.psp = psp;
        this.store = store;
    }

    @Override
    public String loadPage(String date, String cursor, int pageSize) {
        LocalDate day = LocalDate.parse(date);
        PspSettlementPage page = psp.settlementReport(day, cursor, pageSize);
        store.saveLines(day, page.items());
        return page.nextCursor();
    }
}
