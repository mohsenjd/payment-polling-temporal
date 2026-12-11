package com.example.paymentpolling.deadletter;

import com.example.paymentpolling.config.NotificationProperties;
import com.example.paymentpolling.workflow.NotificationReplayWorkflow;
import com.example.paymentpolling.workflow.NotificationReplayWorkflow.ReplayInput;
import com.example.paymentpolling.workflow.TaskQueues;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DeadLetterService {

    private final DeadLetterRepository deadLetters;
    private final WorkflowClient workflowClient;
    private final NotificationProperties notifications;

    public DeadLetterService(DeadLetterRepository deadLetters, WorkflowClient workflowClient,
                             NotificationProperties notifications) {
        this.deadLetters = deadLetters;
        this.workflowClient = workflowClient;
        this.notifications = notifications;
    }

    public List<DeadLetter> list(DeadLetterStatus status) {
        return status == null ? deadLetters.findTop200ByOrderByCreatedAtDesc()
                : deadLetters.findTop200ByStatusOrderByCreatedAtDesc(status);
    }

    public DeadLetter get(UUID id) {
        return deadLetters.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /**
     * Starts a durable replay. The workflow ID is derived from the dead letter, so two clicks on
     * "replay" can't send twice in parallel; after a replay finishes, a new one may be started.
     */
    public void replay(UUID id) {
        DeadLetter dl = requireOpen(get(id));
        NotificationReplayWorkflow wf = workflowClient.newWorkflowStub(NotificationReplayWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId(NotificationReplayWorkflow.workflowId(id.toString()))
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                        .build());
        try {
            WorkflowClient.start(wf::replay, new ReplayInput(id.toString(), dl.getPaymentId().toString(), dl.getChannel(),
                    notifications.toPolicy(), dl.getRefundId() == null ? null : dl.getRefundId().toString()));
        } catch (WorkflowExecutionAlreadyStarted e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A replay of this dead letter is already running");
        }
    }

    /** Close without delivering, e.g. the merchant confirmed the status another way. */
    @Transactional
    public DeadLetter resolve(UUID id, String note) {
        DeadLetter dl = requireOpen(get(id));
        dl.resolve(note);
        return dl;
    }

    private static DeadLetter requireOpen(DeadLetter dl) {
        if (dl.getStatus() != DeadLetterStatus.OPEN) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Dead letter is " + dl.getStatus());
        }
        return dl;
    }
}
