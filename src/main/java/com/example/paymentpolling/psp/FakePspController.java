package com.example.paymentpolling.psp;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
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
 *   <li>Amount ending in <b>.13</b> is always DECLINED; ending in <b>.99</b> never settles (shows expiry).</li>
 *   <li>Amount over <b>10,000</b> is rejected at creation with 422 (shows a non-retryable rejection).</li>
 *   <li>Otherwise 85 % SUCCEEDED, 15 % DECLINED (configurable).</li>
 *   <li>Creates and status reads fail with 503 some of the time (shows activity retries).
 *       Creates are idempotent by {@code Idempotency-Key}, like a real provider.</li>
 * </ul>
 */
@RestController
@RequestMapping("/fake-psp")
public class FakePspController {

    private static final Logger log = LoggerFactory.getLogger(FakePspController.class);

    private record FakePayment(String reference, String clientReference, BigDecimal amount, String currency,
                               Instant settlesAt, PspStatus finalStatus) {
    }

    private static final BigDecimal MAX_AMOUNT = new BigDecimal("10000");

    private final Map<String, FakePayment> byReference = new ConcurrentHashMap<>();
    private final Map<String, String> byIdempotencyKey = new ConcurrentHashMap<>();
    private final double errorRate;
    private final double successRate;
    private final Duration minSettle;
    private final Duration maxSettle;

    public FakePspController(@Value("${demo.psp.fake-error-rate:0.2}") double errorRate,
                             @Value("${demo.psp.fake-success-rate:0.85}") double successRate,
                             @Value("${demo.psp.fake-settle-min:5s}") Duration minSettle,
                             @Value("${demo.psp.fake-settle-max:45s}") Duration maxSettle) {
        this.errorRate = errorRate;
        this.successRate = successRate;
        this.minSettle = minSettle;
        this.maxSettle = maxSettle;
    }

    public record CreateRequest(String clientReference, BigDecimal amount, String currency) {
    }

    @PostMapping("/payments")
    public ResponseEntity<?> create(@RequestHeader("Idempotency-Key") String idempotencyKey, @RequestBody CreateRequest req) {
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
                    : rnd.nextDouble() < successRate ? PspStatus.SUCCEEDED : PspStatus.DECLINED;
            Instant settlesAt = Instant.now().plusMillis(rnd.nextLong(minSettle.toMillis(), maxSettle.toMillis() + 1));
            String ref = "psp_" + Long.toHexString(rnd.nextLong() & Long.MAX_VALUE);
            byReference.put(ref, new FakePayment(ref, req.clientReference(), req.amount(), req.currency(), settlesAt, outcome));
            log.info("[fake-psp] created {} -> will settle as {} at {}", ref, outcome == null ? "NEVER" : outcome, settlesAt);
            return ref;
        });
        return ResponseEntity.ok(view(byReference.get(reference)));
    }

    @GetMapping("/payments/{reference}")
    public ResponseEntity<PspPaymentResponse> get(@PathVariable String reference) {
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            log.info("[fake-psp] simulating 503 for {}", reference);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        FakePayment p = byReference.get(reference);
        return p == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(view(p));
    }

    private static PspPaymentResponse view(FakePayment p) {
        PspStatus status;
        if (p.finalStatus() != null && !Instant.now().isBefore(p.settlesAt())) {
            status = p.finalStatus();
        } else {
            status = Instant.now().getEpochSecond() % 2 == 0 ? PspStatus.PROCESSING : PspStatus.REQUIRES_ACTION;
        }
        String reason = status == PspStatus.DECLINED ? "insufficient_funds" : null;
        return new PspPaymentResponse(p.reference(), p.clientReference(), p.amount(), p.currency(), status, reason);
    }
}
