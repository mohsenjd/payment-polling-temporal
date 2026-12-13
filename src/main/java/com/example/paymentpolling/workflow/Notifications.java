package com.example.paymentpolling.workflow;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.workflow.Workflow;
import java.time.Duration;

/** Shared notification activity options, used by the tracking workflow and the replay workflow. */
final class Notifications {

    private Notifications() {
    }

    /** Retries with backoff for the policy's window; after that the caller dead-letters it. Call from workflow code only. */
    static NotificationActivities stub(NotificationPolicy policy) {
        return Workflow.newActivityStub(NotificationActivities.class,
                ActivityOptions.newBuilder()
                        .setTaskQueue(TaskQueues.NOTIFICATIONS)
                        .setStartToCloseTimeout(CallTimeouts.ACTIVITY)
                        .setScheduleToCloseTimeout(Duration.ofMillis(policy.retryWindowMs()))
                        .setRetryOptions(RetryOptions.newBuilder()
                                .setInitialInterval(CallTimeouts.NOTIFICATION_FIRST_RETRY)
                                .setBackoffCoefficient(2.0)
                                .setMaximumInterval(Duration.ofMillis(policy.maxIntervalMs()))
                                .build())
                        .build());
    }

    /** Human-readable reason, including the last real error underneath a retry timeout. */
    static String describe(Throwable failure) {
        StringBuilder sb = new StringBuilder();
        for (Throwable t = failure.getCause(); t != null; t = t.getCause()) {
            String part = t instanceof ApplicationFailure af
                    ? af.getOriginalMessage() + " (" + simpleName(af.getType()) + ")"
                    : t.getMessage();
            if (part != null && !part.isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(" <- ");
                }
                sb.append(part);
            }
        }
        return sb.isEmpty() ? failure.toString() : sb.toString();
    }

    private static String simpleName(String type) {
        return type == null ? "error" : type.substring(Math.max(type.lastIndexOf('.'), type.lastIndexOf('$')) + 1);
    }
}
