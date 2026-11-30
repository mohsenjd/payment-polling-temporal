package com.example.paymentpolling.psp;

import java.util.List;

/** A page of the changes feed. {@code nextCursor} is null on the last page. */
public record PspChangesPage(List<PspChange> items, String nextCursor) {
}
