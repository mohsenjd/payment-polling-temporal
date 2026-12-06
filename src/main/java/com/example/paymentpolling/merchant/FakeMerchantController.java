package com.example.paymentpolling.merchant;

import com.example.paymentpolling.notification.WebhookSecrets;
import com.example.paymentpolling.notification.WebhookSignature;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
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
 * A stand-in merchant endpoint that receives our webhooks, for every merchant. It does what a well-behaved merchant
 * should: verifies the signature over the raw body and rejects anything older than 5 minutes (a replay), then
 * de-duplicates by event id. It also fails randomly so you can watch the notification activity retry with backoff.
 */
@RestController
@RequestMapping("/fake-merchant")
public class FakeMerchantController {

    private static final Logger log = LoggerFactory.getLogger(FakeMerchantController.class);

    private final List<MerchantNotification> received = new CopyOnWriteArrayList<>();
    private final Map<String, Boolean> seenEventIds = new ConcurrentHashMap<>();
    private final double failureRate;
    private final WebhookSecrets secrets;
    private final ObjectMapper json;
    private volatile boolean outage;

    public FakeMerchantController(@Value("${demo.merchant.fake-failure-rate:0.4}") double failureRate,
                                  WebhookSecrets secrets, ObjectMapper json) {
        this.failureRate = failureRate;
        this.secrets = secrets;
        this.json = json;
    }

    @PostMapping("/webhook")
    public ResponseEntity<String> receive(@RequestHeader(value = WebhookSignature.HEADER, required = false) String signature,
                                          @RequestBody String rawBody) throws JsonProcessingException {
        // Verify over the raw bytes as received, before trusting anything in them. The merchant id only picks which
        // of our secrets to check with; a real merchant has just its own.
        MerchantNotification event = json.readValue(rawBody, MerchantNotification.class);
        var problem = WebhookSignature.verify(signature, rawBody, secrets.currentFor(event.merchantId()), Instant.now(),
                WebhookSignature.DEFAULT_TOLERANCE);
        if (problem.isPresent()) {
            log.warn("[fake-merchant] rejected event {}: {}", event.eventId(), problem.get());
            return ResponseEntity.badRequest().body(problem.get());
        }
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
            log.info("[fake-merchant] received {} for payment {} (signature verified)", event.status(), event.paymentId());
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
