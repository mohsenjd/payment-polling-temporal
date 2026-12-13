package com.example.paymentpolling.psp;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import com.example.paymentpolling.psp.FakePspStore.FakePayment;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * A stand-in for a payment provider that has NO webhooks. It lives in the same app only to keep
 * the demo self-contained; the rest of the code talks to it over HTTP like a real provider.
 *
 * <p>Behaviour, chosen so every path of the workflow can be seen:
 * <ul>
 *   <li>A payment sits in PROCESSING / REQUIRES_ACTION for a random 5–45 s (configurable), then settles.</li>
 *   <li>Amount ending in <b>.13</b> is always DECLINED; ending in <b>.99</b> never settles (shows expiry);
 *       ending in <b>.98</b> SUCCEEDS only after {@code demo.psp.fake-late-settle} (4 min), i.e. after our
 *       polling gave up (shows reconciliation of a late success); ending in <b>.97</b> is accepted and then
 *       "lost": status reads and lookups answer 404 (shows giving up on a reference the provider doesn't know).</li>
 *   <li>{@code GET /payments?clientReference=…} finds a payment by our id.</li>
 *   <li>{@code POST /payments/{ref}/refunds} refunds (part of) a SUCCEEDED payment, never more than was paid (422);
 *       idempotent by {@code Idempotency-Key}. A refund amount ending in <b>.13</b> FAILS; others succeed after
 *       {@code demo.psp.fake-refund-settle-min/max}. {@code GET /refunds/{ref}} reads it.</li>
 *   <li>{@code POST /payments/{ref}/cancel} cancels a payment that hasn't settled; once it has, 409 with its final
 *       status (the cancel came too late).</li>
 *   <li>{@code GET /settlements?date=YYYY-MM-DD} is the daily settlement report (UTC days, cursor paging): settled
 *       payments and refunds, plus chargebacks. Amount ending in <b>.96</b> succeeds, then is charged back
 *       {@code demo.psp.fake-chargeback-after} later; ending in <b>.95</b> succeeds but settles 0.50 short.</li>
 *   <li>Amount over <b>10,000</b> is rejected at creation with 422 (shows a non-retryable rejection).</li>
 *   <li>Otherwise 85 % SUCCEEDED, 15 % DECLINED (configurable).</li>
 *   <li>{@code GET /payments/changes?since=…} lists status changes in bulk, with cursor paging.</li>
 *   <li>Creates, status reads and the changes feed fail with 503 some of the time (shows activity retries).
 *       Creates are idempotent by {@code Idempotency-Key}, like a real provider.</li>
 *   <li>Its payments live in Postgres ({@link FakePspStore}), so it still knows them after an app restart.</li>
 * </ul>
 */
@RestController
@RequestMapping("/fake-psp")
public class FakePspController {

    private static final Logger log = LoggerFactory.getLogger(FakePspController.class);

    /** Calls per endpoint, so the two polling modes can be compared (GET /fake-psp/stats). */
    private final Map<String, AtomicLong> calls = new ConcurrentHashMap<>();

    private static final BigDecimal MAX_AMOUNT = new BigDecimal("10000");

    private final FakePspStore store;
    private final double errorRate;
    private final double successRate;
    private final Duration minSettle;
    private final Duration maxSettle;
    private final Duration lateSettle;
    private final Duration minRefundSettle;
    private final Duration maxRefundSettle;
    private final Duration chargebackAfter;

    FakePspController(FakePspStore store,
                      @Value("${demo.psp.fake-error-rate:0.2}") double errorRate,
                      @Value("${demo.psp.fake-success-rate:0.85}") double successRate,
                      @Value("${demo.psp.fake-settle-min:5s}") Duration minSettle,
                      @Value("${demo.psp.fake-settle-max:45s}") Duration maxSettle,
                      @Value("${demo.psp.fake-late-settle:4m}") Duration lateSettle,
                      @Value("${demo.psp.fake-refund-settle-min:3s}") Duration minRefundSettle,
                      @Value("${demo.psp.fake-refund-settle-max:12s}") Duration maxRefundSettle,
                      @Value("${demo.psp.fake-chargeback-after:1m}") Duration chargebackAfter) {
        this.chargebackAfter = chargebackAfter;
        this.minRefundSettle = minRefundSettle;
        this.maxRefundSettle = maxRefundSettle;
        this.store = store;
        this.lateSettle = lateSettle;
        this.errorRate = errorRate;
        this.successRate = successRate;
        this.minSettle = minSettle;
        this.maxSettle = maxSettle;
    }

    public record CreateRequest(String clientReference, BigDecimal amount, String currency) {
    }

    @PostMapping("/payments")
    public ResponseEntity<?> create(@RequestHeader("Idempotency-Key") String idempotencyKey, @RequestBody CreateRequest req) {
        count("create");
        if (req.amount().compareTo(MAX_AMOUNT) > 0) {
            log.info("[fake-psp] rejecting {}: amount_too_large", req.clientReference());
            return ResponseEntity.unprocessableEntity().body("amount_too_large");
        }
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 on create for {}", req.clientReference());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        var rnd = ThreadLocalRandom.current();
        int cents = req.amount().remainder(BigDecimal.ONE).movePointRight(2).intValue();
        PspStatus outcome = cents == 13 ? PspStatus.DECLINED
                : cents == 99 ? null // never settles
                : cents == 98 ? PspStatus.SUCCEEDED // but late, see below
                : cents == 96 || cents == 95 ? PspStatus.SUCCEEDED // then a chargeback / settles short (settlement report)
                : rnd.nextDouble() < successRate ? PspStatus.SUCCEEDED : PspStatus.DECLINED;
        Instant settlesAt = cents == 98 ? Instant.now().plus(lateSettle)
                : Instant.now().plusMillis(rnd.nextLong(minSettle.toMillis(), maxSettle.toMillis() + 1));
        String ref = "psp_" + Long.toHexString(rnd.nextLong() & Long.MAX_VALUE);
        boolean lost = cents == 97;
        // The outcome is drawn now but only stored if this key is new: a retried create gets the original.
        FakePayment p = store.createIfAbsent(idempotencyKey, new FakePayment(ref, req.clientReference(), req.amount(),
                req.currency(), Instant.now(), settlesAt, outcome, lost));
        if (p.reference().equals(ref)) {
            log.info("[fake-psp] created {} -> {}", ref, lost ? "will forget it (404 from now on)"
                    : "will settle as " + (outcome == null ? "NEVER" : outcome) + " at " + settlesAt);
        }
        return ResponseEntity.ok(view(p));
    }

    @GetMapping("/payments/{reference}")
    public ResponseEntity<PspPaymentResponse> get(@PathVariable String reference) {
        count("status");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 for {}", reference);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return store.byReference(reference)
                .filter(p -> !p.lost())
                .map(p -> ResponseEntity.ok(view(p)))
                .orElse(ResponseEntity.notFound().build());
    }

    public record RefundCreateRequest(BigDecimal amount, String currency) {
    }

    @PostMapping("/payments/{reference}/refunds")
    public ResponseEntity<?> refund(@RequestHeader("Idempotency-Key") String idempotencyKey, @PathVariable String reference,
                                    @RequestBody RefundCreateRequest req) {
        count("refund");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 on refund of {}", reference);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        var existing = store.refundByKey(idempotencyKey);
        if (existing.isPresent()) {
            return ResponseEntity.ok(refundView(existing.get())); // a retried request: the same refund
        }
        var payment = store.byReference(reference).filter(p -> !p.lost());
        if (payment.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        FakePayment p = payment.get();
        if (!p.settled(Instant.now()) || p.finalStatus() != PspStatus.SUCCEEDED) {
            return ResponseEntity.unprocessableEntity().body("payment_not_refundable");
        }
        if (!p.currency().equals(req.currency())) {
            return ResponseEntity.unprocessableEntity().body("currency_mismatch");
        }
        if (store.refundedTotal(reference).add(req.amount()).compareTo(p.amount()) > 0) {
            return ResponseEntity.unprocessableEntity().body("amount_exceeds_refundable");
        }
        var rnd = ThreadLocalRandom.current();
        boolean declined = req.amount().remainder(BigDecimal.ONE).movePointRight(2).intValue() == 13;
        Instant settles = Instant.now().plusMillis(rnd.nextLong(minRefundSettle.toMillis(), maxRefundSettle.toMillis() + 1));
        String ref = "re_" + Long.toHexString(rnd.nextLong() & Long.MAX_VALUE);
        var refund = store.createRefundIfAbsent(idempotencyKey, new FakePspStore.FakeRefund(ref, reference, req.amount(),
                req.currency(), Instant.now(), settles, declined ? PspRefundStatus.FAILED : PspRefundStatus.SUCCEEDED,
                declined ? "refund_declined" : null));
        log.info("[fake-psp] refund {} of {} {} for {}: will settle as {} at {}", refund.reference(), refund.amount(),
                refund.currency(), reference, refund.finalStatus(), refund.settlesAt());
        return ResponseEntity.ok(refundView(refund));
    }

    @GetMapping("/refunds/{reference}")
    public ResponseEntity<PspRefundResponse> getRefund(@PathVariable String reference) {
        count("refund-status");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return store.refundByReference(reference).map(r -> ResponseEntity.ok(refundView(r)))
                .orElse(ResponseEntity.notFound().build());
    }

    private static PspRefundResponse refundView(FakePspStore.FakeRefund r) {
        PspRefundStatus status = r.status(Instant.now());
        return new PspRefundResponse(r.reference(), r.paymentReference(), r.amount(), r.currency(), status,
                status == PspRefundStatus.FAILED ? r.declineReason() : null);
    }

    @PostMapping("/payments/{reference}/cancel")
    public ResponseEntity<PspPaymentResponse> cancel(@PathVariable String reference) {
        count("cancel");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 on cancel of {}", reference);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        boolean canceled = store.cancelIfUnsettled(reference, Instant.now());
        return store.byReference(reference)
                .filter(p -> !p.lost())
                .map(p -> {
                    log.info("[fake-psp] cancel {}: {}", reference, canceled ? "canceled" : "too late, already " + p.finalStatus());
                    return ResponseEntity.status(canceled ? HttpStatus.OK : HttpStatus.CONFLICT).body(view(p));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    /** Lookup by our id (clientReference), for payments whose create response never reached us. */
    @GetMapping(value = "/payments", params = "clientReference")
    public ResponseEntity<PspPaymentResponse> findByClientReference(@RequestParam String clientReference) {
        count("lookup");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 on lookup of {}", clientReference);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return store.byClientReference(clientReference)
                .map(p -> ResponseEntity.ok(view(p)))
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * The bulk endpoint: every payment whose status changed at or after {@code since}, ordered by
     * (updatedAt, reference). The cursor is the last item's (updatedAt, reference), so paging is stable
     * even when many changes share a timestamp.
     */
    @GetMapping("/payments/changes")
    public ResponseEntity<PspChangesPage> changes(@RequestParam Instant since,
                                                  @RequestParam(required = false) String cursor,
                                                  @RequestParam(defaultValue = "100") int limit) {
        count("changes");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 on changes feed");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        Instant now = Instant.now();
        Comparator<PspChange> order = Comparator.comparing(PspChange::updatedAt).thenComparing(PspChange::reference);
        PspChange after = cursor == null ? null : decodeCursor(cursor);
        List<PspChange> matching = store.changedSince(since).stream()
                .map(p -> {
                    PspPaymentResponse v = view(p);
                    return new PspChange(p.reference(), p.clientReference(), v.status(), v.declineReason(), p.updatedAt(now));
                })
                .filter(c -> !c.updatedAt().isBefore(since))
                .filter(c -> after == null || order.compare(c, after) > 0)
                .sorted(order)
                .limit(limit + 1L)
                .toList();
        boolean more = matching.size() > limit;
        List<PspChange> page = more ? matching.subList(0, limit) : matching;
        String next = more ? encodeCursor(page.get(page.size() - 1)) : null;
        return ResponseEntity.ok(new PspChangesPage(page, next));
    }

    /**
     * The settlement report for one UTC day, so far: settled payments and refunds and chargebacks, ordered by
     * (settledAt, type, reference), {@code limit} per page. The cursor is the last line's position, so paging is
     * stable. Fails with 503 some of the time, like the other endpoints.
     */
    @GetMapping("/settlements")
    public ResponseEntity<PspSettlementPage> settlements(@RequestParam LocalDate date,
                                                         @RequestParam(required = false) String cursor,
                                                         @RequestParam(defaultValue = "100") int limit) {
        count("settlements");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 on the settlement report");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        Instant from = date.atStartOfDay(ZoneOffset.UTC).toInstant();
        List<PspSettlementLine> all = store.settledBetween(from, from.plus(Duration.ofDays(1)), Instant.now(), chargebackAfter);
        int start = 0;
        if (cursor != null) {
            while (start < all.size() && !settlementCursor(all.get(start)).equals(cursor)) {
                start++;
            }
            start = Math.min(start + 1, all.size());
        }
        List<PspSettlementLine> page = all.subList(start, Math.min(start + limit, all.size()));
        String next = start + limit < all.size() ? settlementCursor(page.get(page.size() - 1)) : null;
        return ResponseEntity.ok(new PspSettlementPage(date.toString(), page, next));
    }

    private static String settlementCursor(PspSettlementLine l) {
        return l.settledAt().toEpochMilli() + "_" + l.type() + "_" + l.reference();
    }

    @GetMapping("/stats")
    public Map<String, Long> stats() {
        return new TreeMap<>(calls.entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().get())));
    }

    private void count(String endpoint) {
        calls.computeIfAbsent(endpoint, k -> new AtomicLong()).incrementAndGet();
    }

    private static String encodeCursor(PspChange c) {
        return c.updatedAt().toEpochMilli() + "_" + c.reference();
    }

    private static PspChange decodeCursor(String cursor) {
        int i = cursor.indexOf('_');
        return new PspChange(cursor.substring(i + 1), null, null, null, Instant.ofEpochMilli(Long.parseLong(cursor.substring(0, i))));
    }

    private static PspPaymentResponse view(FakePayment p) {
        PspStatus status;
        if (p.settled(Instant.now())) {
            status = p.finalStatus();
        } else {
            status = Instant.now().getEpochSecond() % 2 == 0 ? PspStatus.PROCESSING : PspStatus.REQUIRES_ACTION;
        }
        String reason = status == PspStatus.DECLINED ? "insufficient_funds" : null;
        return new PspPaymentResponse(p.reference(), p.clientReference(), p.amount(), p.currency(), status, reason);
    }
}
