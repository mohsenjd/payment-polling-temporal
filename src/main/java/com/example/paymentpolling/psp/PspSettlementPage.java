package com.example.paymentpolling.psp;

import java.util.List;

/** A page of a day's settlement report. {@code nextCursor} is null on the last page. */
public record PspSettlementPage(String date, List<PspSettlementLine> items, String nextCursor) {
}
