package com.example.paymentpolling.workflow;

/**
 * What one run found for its day.
 *
 * @param lines         report lines for the day
 * @param matched       lines that agree with our records
 * @param pending       lines whose payment or refund we are still tracking (not final yet here): checked again on a re-run
 * @param discrepancies discrepancies found by this run (report lines that don't match, and our records missing from it)
 * @param newlyFound    of those, the ones no earlier run had found
 * @param cleared       open discrepancies of earlier runs that this one no longer finds
 */
public record SettlementResult(int lines, int matched, int pending, int discrepancies, int newlyFound, int cleared) {
}
