package com.example.paymentpolling.workflow;

/**
 * Returned by the workflow's query method: what the tracker is doing right now.
 *
 * @param polls           status calls this workflow made itself
 * @param providerUpdates updates pushed to it by the bulk changes feed
 */
public record TrackingProgress(String phase, int polls, int pollErrors, int providerUpdates, String lastPspStatus,
                               String nextPollAt) {
}
