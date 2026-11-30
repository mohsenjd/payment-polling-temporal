package com.example.paymentpolling.workflow;

/** Result of reading and dispatching one page of the provider's changes feed. */
public record SyncPageResult(String nextCursor, long maxUpdatedAtEpochMs, int changes, int signalled) {
}
