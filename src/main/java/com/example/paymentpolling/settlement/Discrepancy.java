package com.example.paymentpolling.settlement;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** One disagreement between the settlement report and our records. OPEN until a person resolves it, or a re-run clears it. */
public record Discrepancy(UUID id, LocalDate settlementDate, DiscrepancyKind kind, String reference, UUID paymentId,
                          UUID refundId, String merchantId, String ours, String theirs, BigDecimal amount, String currency,
                          String status, Instant foundAt, Instant resolvedAt, String resolvedBy, String resolutionNote) {
}
