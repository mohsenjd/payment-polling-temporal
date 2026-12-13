package com.example.paymentpolling.workflow;

import com.example.paymentpolling.chargeback.ChargebackStore;
import io.temporal.spring.boot.ActivityImpl;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
@ActivityImpl(taskQueues = TaskQueues.PAYMENT_WORKFLOWS)
public class ChargebackActivitiesImpl implements ChargebackActivities {

    private final ChargebackStore store;

    public ChargebackActivitiesImpl(ChargebackStore store) {
        this.store = store;
    }

    @Override
    public void markNotified(String chargebackId) {
        store.notified(UUID.fromString(chargebackId));
    }
}
