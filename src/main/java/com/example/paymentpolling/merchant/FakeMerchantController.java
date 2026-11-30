package com.example.paymentpolling.merchant;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * A stand-in merchant endpoint that receives our webhooks. It fails randomly so you can watch
 * the notification activity retry with backoff, and it de-duplicates by event id the way a
 * well-behaved merchant should.
 */
@RestController
@RequestMapping("/fake-merchant")
public class FakeMerchantController {

    private static final Logger log = LoggerFactory.getLogger(FakeMerchantController.class);

    private final List<MerchantNotification> received = new CopyOnWriteArrayList<>();
    private final Map<String, Boolean> seenEventIds = new ConcurrentHashMap<>();
    private final double failureRate;
    private volatile boolean outage;

    public FakeMerchantController(@Value("${demo.merchant.fake-failure-rate:0.4}") double failureRate) {
        this.failureRate = failureRate;
    }

    @PostMapping("/webhook")
    public ResponseEntity<Void> receive(@RequestHeader("X-Signature") String signature,
                                        @RequestBody MerchantNotification event) {
        if (outage) {
            log.info("[fake-merchant] outage: rejecting event {}", event.eventId());
            return ResponseEntity.status(503).build();
        }
        if (ThreadLocalRandom.current().nextDouble() < failureRate) {
            log.info("[fake-merchant] simulating 500 for event {}", event.eventId());
            return ResponseEntity.internalServerError().build();
        }
        if (seenEventIds.putIfAbsent(event.eventId(), true) == null) {
            received.add(event);
            log.info("[fake-merchant] received {} for payment {} (sig {}…)", event.status(), event.paymentId(),
                    signature.substring(0, Math.min(12, signature.length())));
        } else {
            log.info("[fake-merchant] duplicate event {} ignored", event.eventId());
        }
        return ResponseEntity.ok().build();
    }

    /** Simulate the merchant's endpoint being down: every delivery fails until switched off again. */
    @PostMapping("/outage")
    public Map<String, Boolean> outage(@RequestParam boolean down) {
        outage = down;
        log.info("[fake-merchant] outage {}", down ? "ON" : "OFF");
        return Map.of("down", down);
    }

    @GetMapping("/webhook")
    public List<MerchantNotification> list() {
        return received;
    }
}
