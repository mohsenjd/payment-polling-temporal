package com.example.paymentpolling.settlement;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.config.SettlementProperties;
import com.example.paymentpolling.workflow.SettlementWorkflow;
import com.example.paymentpolling.workflow.TaskQueues;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SettlementService {

    private final SettlementStore store;
    private final WorkflowClient client;
    private final SettlementProperties props;
    private final AuditTrail audit;
    private final TransactionTemplate tx;
    private final Clock clock = Clock.systemUTC();

    public SettlementService(SettlementStore store, WorkflowClient client, SettlementProperties props, AuditTrail audit,
                             TransactionTemplate tx) {
        this.store = store;
        this.client = client;
        this.props = props;
        this.audit = audit;
        this.tx = tx;
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(ZoneOffset.UTC));
    }

    /**
     * Starts the day's run (again). Today is allowed and reconciles the report so far; a re-run of a finished day
     * clears what it no longer finds. @return false if a run for the day is already going
     */
    public boolean start(LocalDate date) {
        if (date.isAfter(today())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No settlement report for a future day: " + date);
        }
        SettlementWorkflow wf = client.newWorkflowStub(SettlementWorkflow.class, WorkflowOptions.newBuilder()
                .setWorkflowId(SettlementWorkflow.workflowId(date.toString()))
                .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .build());
        try {
            WorkflowClient.start(wf::reconcile, new SettlementWorkflow.Input(date.toString(), props.pageSize()));
            return true;
        } catch (WorkflowExecutionAlreadyStarted e) {
            return false;
        }
    }

    public record DayView(LocalDate date, SettlementStore.Run run, List<SettlementStore.Total> totals,
                          List<SettlementStore.Counts> discrepancies) {
    }

    public DayView day(LocalDate date) {
        var run = store.run(date).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "Not reconciled yet: POST /api/admin/settlements/" + date + "/run"));
        return new DayView(date, run, store.totals(date), store.counts(date));
    }

    public List<SettlementStore.Run> recent(int limit) {
        return store.recentRuns(limit);
    }

    public List<Discrepancy> discrepancies(String status, LocalDate date, DiscrepancyKind kind, int limit) {
        return store.discrepancies(status, date, kind, limit);
    }

    /** Close it with what was done, e.g. "disputed the chargeback, case 123". Audited. */
    public Discrepancy resolve(UUID id, String note, Actor actor) {
        if (note == null || note.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A note saying what was done is required");
        }
        String cleaned = note.strip();
        return tx.execute(s -> {
            Discrepancy d = store.discrepancy(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            if (!store.resolve(id, actor.describe(), cleaned)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Discrepancy is " + d.status() + ", not OPEN");
            }
            audit.record(AuditEvent.of(actor, AuditAction.SETTLEMENT_DISCREPANCY_RESOLVED).subject(id)
                    .merchant(d.merchantId()).payment(d.paymentId()).refund(d.refundId())
                    .detail("kind", d.kind().name()).detail("date", d.settlementDate().toString()).detail("note", cleaned));
            return store.discrepancy(id).orElseThrow();
        });
    }
}
