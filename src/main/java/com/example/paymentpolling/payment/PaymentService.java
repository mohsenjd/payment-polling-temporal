package com.example.paymentpolling.payment;

import com.example.paymentpolling.config.PollingProperties;
import com.example.paymentpolling.psp.PspClient;
import com.example.paymentpolling.workflow.PaymentTrackingWorkflow;
import com.example.paymentpolling.workflow.TaskQueues;
import com.example.paymentpolling.workflow.TrackPaymentInput;
import com.example.paymentpolling.workflow.TrackingProgress;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final PspClient psp;
    private final WorkflowClient workflowClient;
    private final PollingProperties polling;
    private final String defaultCallbackUrl;

    public PaymentService(PaymentRepository payments, PspClient psp, WorkflowClient workflowClient,
                          PollingProperties polling,
                          @org.springframework.beans.factory.annotation.Value("${demo.default-merchant-callback-url}") String defaultCallbackUrl) {
        this.payments = payments;
        this.psp = psp;
        this.workflowClient = workflowClient;
        this.polling = polling;
        this.defaultCallbackUrl = defaultCallbackUrl;
    }

    /**
     * Creates the payment at the provider, stores it, and starts one tracking workflow for it.
     * The workflow ID is derived from the payment ID, so Temporal itself guarantees there is
     * never more than one poller per payment.
     */
    @Transactional
    public Payment create(CreatePaymentRequest req) {
        String callback = Optional.ofNullable(req.merchantCallbackUrl()).filter(s -> !s.isBlank()).orElse(defaultCallbackUrl);
        Payment payment = new Payment(req.merchantId(), req.amount(), req.currency().toUpperCase(), req.customerEmail(), callback);

        String pspReference = psp.createPayment(payment.getId(), payment.getAmount(), payment.getCurrency());
        payment.assignPspReference(pspReference);
        payments.save(payment);

        PaymentTrackingWorkflow workflow = workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId(workflowId(payment.getId()))
                        .setTaskQueue(TaskQueues.PAYMENT_WORKFLOWS)
                        .build());
        WorkflowClient.start(workflow::track, TrackPaymentInput.start(payment.getId(), pspReference, polling.toConfig()));

        log.info("Payment {} created at PSP as {}, tracking workflow started", payment.getId(), pspReference);
        return payment;
    }

    public Optional<PaymentView> find(UUID id) {
        return payments.findById(id).map(p -> PaymentView.of(p, queryProgress(id)));
    }

    /** Ask the workflow to poll right away instead of waiting for its next timer (e.g. support clicked "refresh"). */
    public void checkNow(UUID id) {
        workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class, workflowId(id)).checkNow();
    }

    private TrackingProgress queryProgress(UUID id) {
        try {
            return workflowClient.newWorkflowStub(PaymentTrackingWorkflow.class, workflowId(id)).progress();
        } catch (Exception e) {
            // Query can fail if the workflow history was archived or the worker is down; the DB row is still authoritative.
            log.debug("Could not query workflow for {}: {}", id, e.getMessage());
            return null;
        }
    }

    public static String workflowId(UUID paymentId) {
        return "payment-" + paymentId;
    }
}
