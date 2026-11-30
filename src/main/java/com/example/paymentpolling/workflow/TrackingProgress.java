package com.example.paymentpolling.workflow;

/** Returned by the workflow's query method: what the poller is doing right now. */
public record TrackingProgress(String phase, int polls, int pollErrors, String lastPspStatus, String nextPollAt) {
}
