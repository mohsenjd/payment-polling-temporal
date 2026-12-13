package com.example.paymentpolling.settlement;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.ZoneOffset;
import org.springframework.stereotype.Component;

/**
 * {@code settlement.discrepancies.found{kind}}: newly found discrepancies (counted once, not on every re-run).
 * {@code settlement.discrepancies.open}: waiting for a person. {@code settlement.reconciled.through}: end of the
 * latest UTC day reconciled in full (a run of today doesn't count), epoch seconds (NaN until the first day is), for SettlementNotReconciled.
 */
@Component
public class SettlementMetrics {

    private final MeterRegistry registry;

    public SettlementMetrics(MeterRegistry registry, SettlementStore store) {
        this.registry = registry;
        for (DiscrepancyKind kind : DiscrepancyKind.values()) {
            registry.counter("settlement.discrepancies.found", "kind", kind.name());
        }
        Gauge.builder("settlement.discrepancies.open", store, SettlementStore::countOpen)
                .description("Settlement discrepancies waiting for a person")
                .register(registry);
        Gauge.builder("settlement.reconciled.through", store, s -> s.latestReconciled()
                        .map(d -> (double) d.plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()).orElse(Double.NaN))
                .description("End of the latest UTC day whose settlement report was reconciled, epoch seconds")
                .baseUnit("seconds")
                .register(registry);
    }

    void found(DiscrepancyKind kind) {
        registry.counter("settlement.discrepancies.found", "kind", kind.name()).increment();
    }
}
