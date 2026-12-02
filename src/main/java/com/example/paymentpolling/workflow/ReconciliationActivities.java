package com.example.paymentpolling.workflow;

import com.example.paymentpolling.reconciliation.ReconciliationStatus;
import io.temporal.activity.ActivityInterface;

/** Database side of a reconciliation. Every method is idempotent. */
@ActivityInterface
public interface ReconciliationActivities {

    /** Creates the CHECKING record if there is none yet. */
    void begin(String paymentId, String pspReference);

    void recordOutcome(String paymentId, ReconciliationStatus status, String providerStatus, String pspReference, String detail);

    /**
     * Marks the payment SUCCEEDED (from EXPIRED) and the reconciliation ACCEPTED, in one transaction.
     *
     * @return true if the calling workflow made the change (in this or an earlier attempt), so it owns the notifications
     */
    boolean acceptLateSuccess(String paymentId);

    void resolve(String paymentId, String note);
}
