package com.example.paymentpolling.workflow;

/** Running totals of the bulk sync, returned by its query and carried across continue-as-new. */
public record SyncStatus(String watermark, long passes, long pages, long changesSeen, long signalled,
                         long failedPasses, String lastPassAt) {

    public static SyncStatus empty() {
        return new SyncStatus(null, 0, 0, 0, 0, 0, null);
    }
}
