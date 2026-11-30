package com.example.paymentpolling.workflow;

/**
 * Work is split across task queues so each kind can be scaled and throttled on its own:
 * polling the provider is rate-limited globally, notifications are not held back by it.
 */
public final class TaskQueues {
    /** Workflow code plus the local DB activity. */
    public static final String PAYMENT_WORKFLOWS = "payment-workflows";
    /** Calls to the payment provider; capped at the provider's rate limit across all workers. */
    public static final String PSP_POLLING = "psp-polling";
    /** Customer emails and merchant webhooks. */
    public static final String NOTIFICATIONS = "notifications";

    private TaskQueues() {
    }
}
