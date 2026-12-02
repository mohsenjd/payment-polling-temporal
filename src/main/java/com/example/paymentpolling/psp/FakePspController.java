package com.example.paymentpolling.psp;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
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
 *       polling gave up (shows reconciliation of a late success).</li>
 *   <li>{@code GET /payments?clientReference=…} finds a payment by our id.</li>
 *   <li>Amount over <b>10,000</b> is rejected at creation with 422 (shows a non-retryable rejection).</li>
 *   <li>Otherwise 85 % SUCCEEDED, 15 % DECLINED (configurable).</li>
 *   <li>{@code GET /payments/changes?since=…} lists status changes in bulk, with cursor paging.</li>
 *   <li>Creates, status reads and the changes feed fail with 503 some of the time (shows activity retries).
 *       Creates are idempotent by {@code Idempotency-Key}, like a real provider.</li>
 * </ul>
 */
@RestController
@RequestMapping("/fake-psp")
public class FakePspController {

    private static final Logger log = LoggerFactory.getLogger(FakePspController.class);

    private record FakePayment(String reference, String clientReference, BigDecimal amount, String currency,
                               Instant createdAt, Instant settlesAt, PspStatus finalStatus) {

        boolean settled(Instant now) {
            return finalStatus != null && !now.isBefore(settlesAt);
        }

        /** When the status last changed, as the changes feed reports it. */
        Instant updatedAt(Instant now) {
            return settled(now) ? settlesAt : createdAt;
        }
    }

    /** Calls per endpoint, so the two polling modes can be compared (GET /fake-psp/stats). */
    private final Map<String, AtomicLong> calls = new ConcurrentHashMap<>();

    private static final BigDecimal MAX_AMOUNT = new BigDecimal("10000");

    private final Map<String, FakePayment> byReference = new ConcurrentHashMap<>();
    private final Map<String, String> byIdempotencyKey = new ConcurrentHashMap<>();
    private final double errorRate;
    private final double successRate;
    private final Duration minSettle;
    private final Duration maxSettle;
    private final Duration lateSettle;

    public FakePspController(@Value("${demo.psp.fake-error-rate:0.2}") double errorRate,
                             @Value("${demo.psp.fake-success-rate:0.85}") double successRate,
                             @Value("${demo.psp.fake-settle-min:5s}") Duration minSettle,
                             @Value("${demo.psp.fake-settle-max:45s}") Duration maxSettle,
                             @Value("${demo.psp.fake-late-settle:4m}") Duration lateSettle) {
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
        String reference = byIdempotencyKey.computeIfAbsent(idempotencyKey, k -> {
            var rnd = ThreadLocalRandom.current();
            int cents = req.amount().remainder(BigDecimal.ONE).movePointRight(2).intValue();
            PspStatus outcome = cents == 13 ? PspStatus.DECLINED
                    : cents == 99 ? null // never settles
                    : cents == 98 ? PspStatus.SUCCEEDED // but late, see below
                    : rnd.nextDouble() < successRate ? PspStatus.SUCCEEDED : PspStatus.DECLINED;
            Instant settlesAt = cents == 98 ? Instant.now().plus(lateSettle)
                    : Instant.now().plusMillis(rnd.nextLong(minSettle.toMillis(), maxSettle.toMillis() + 1));
            String ref = "psp_" + Long.toHexString(rnd.nextLong() & Long.MAX_VALUE);
            byReference.put(ref, new FakePayment(ref, req.clientReference(), req.amount(), req.currency(), Instant.now(), settlesAt, outcome));
            log.info("[fake-psp] created {} -> will settle as {} at {}", ref, outcome == null ? "NEVER" : outcome, settlesAt);
            return ref;
        });
        return ResponseEntity.ok(view(byReference.get(reference)));
    }

    @GetMapping("/payments/{reference}")
    public ResponseEntity<PspPaymentResponse> get(@PathVariable String reference) {
        count("status");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 for {}", reference);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        FakePayment p = byReference.get(reference);
        return p == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(view(p));
    }

    /** Lookup by our id (clientReference), for payments whose create response never reached us. */
    @GetMapping(value = "/payments", params = "clientReference")
    public ResponseEntity<PspPaymentResponse> findByClientReference(@RequestParam String clientReference) {
        count("lookup");
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 on lookup of {}", clientReference);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return byReference.values().stream()
                .filter(p -> clientReference.equals(p.clientReference()))
                .findFirst()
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
        List<PspChange> matching = byReference.values().stream()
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
