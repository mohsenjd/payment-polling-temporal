package com.example.paymentpolling.workflow;

import java.time.Duration;

/**
 * Timeouts of the HTTP calls to the provider and to merchants, and of the activities that make them. The client must
 * give up before Temporal does: then a slow call fails as an error the activity reports and retries, rather than
 * being cut off by Temporal mid-call. Checked when this class loads, so a change that breaks it can't start.
 */
public final class CallTimeouts {

    public static final Duration CONNECT = Duration.ofSeconds(3);
    public static final Duration READ = Duration.ofSeconds(10);
    /** Start-to-close of every activity that makes one such call. */
    public static final Duration ACTIVITY = Duration.ofSeconds(15);
    /**
     * Wait before a customer email or merchant webhook is first retried. {@code demo.notifications.max-interval} may
     * not be below it: Temporal refuses such a retry policy, and nothing would be sent.
     */
    public static final Duration NOTIFICATION_FIRST_RETRY = Duration.ofSeconds(2);

    static {
        check(CONNECT, READ, ACTIVITY);
    }

    private CallTimeouts() {
    }

    public static void check(Duration connect, Duration read, Duration activity) {
        if (connect.plus(read).compareTo(activity) >= 0) {
            throw new IllegalStateException("HTTP connect (" + connect + ") + read (" + read
                    + ") timeouts must be below the activity timeout (" + activity + "): the client has to give up first");
        }
    }
}
