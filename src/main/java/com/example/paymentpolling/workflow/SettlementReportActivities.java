package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityInterface;

/** Provider side of a settlement run: runs on the provider's (rate-limited) task queue. */
@ActivityInterface
public interface SettlementReportActivities {

    /** Fetches one page of the day's report and stores its lines (upsert). @return the next cursor, or null */
    String loadPage(String date, String cursor, int pageSize);
}
