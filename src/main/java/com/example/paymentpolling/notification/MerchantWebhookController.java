package com.example.paymentpolling.notification;

import com.example.paymentpolling.audit.Actor;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** A merchant's webhook settings, by API key (the merchant comes from the key). */
@RestController
@RequestMapping("/api/webhook")
public class MerchantWebhookController {

    private final MerchantWebhookService service;
    private final WebhookDeliveryService deliveries;
    private final WebhookHealthService health;

    public MerchantWebhookController(MerchantWebhookService service, WebhookDeliveryService deliveries,
                                     WebhookHealthService health) {
        this.service = service;
        this.deliveries = deliveries;
        this.health = health;
    }

    public record ContactRequest(String email) {
    }

    /** How your endpoint is doing: HEALTHY, FAILING (and when it would be paused) or PAUSED (and how much is held). */
    @GetMapping("/health")
    public WebhookHealthService.Status health(Authentication merchant) {
        return health.status(merchant.getName());
    }

    /** Where we write when your endpoint keeps failing or is paused; {@code {"email": null}}: nobody. */
    @PutMapping("/contact")
    public WebhookHealthService.Status contact(@RequestBody(required = false) ContactRequest body, Authentication merchant) {
        return health.setContact(merchant.getName(), body == null ? null : body.email(), Actor.of(merchant));
    }

    @GetMapping
    public MerchantWebhookService.Settings get(Authentication merchant) {
        return service.settings(merchant.getName());
    }

    public record UrlRequest(String url) {
    }

    /** Sets the default callback URL; {@code {"url": null}} goes back to the app default. */
    @PutMapping
    public MerchantWebhookService.Settings put(@RequestBody(required = false) UrlRequest body, Authentication merchant) {
        return service.setUrl(merchant.getName(), body == null ? null : body.url(), Actor.of(merchant));
    }

    /** 201 with the new secret, shown only now. */
    @PostMapping("/secrets")
    public ResponseEntity<MerchantWebhookService.NewSecret> createSecret(Authentication merchant) {
        return ResponseEntity.status(HttpStatus.CREATED).header("Cache-Control", "no-store")
                .body(service.createSecret(merchant.getName(), Actor.of(merchant)));
    }

    @DeleteMapping("/secrets/{id}")
    public ResponseEntity<Void> retireSecret(@PathVariable UUID id, Authentication merchant) {
        service.retireSecret(merchant.getName(), id, Actor.of(merchant));
        return ResponseEntity.noContent().build();
    }

    /** 200 either way; {@code delivered} says whether the merchant's endpoint accepted it. */
    @PostMapping("/test")
    public MerchantWebhookService.TestResult test(Authentication merchant) {
        return service.test(merchant.getName());
    }

    /** Delivery attempts, newest first; {@code next} is the {@code before} for the next page. */
    @GetMapping("/deliveries")
    public WebhookDeliveryService.Page deliveries(@RequestParam(required = false) String type,
                                                  @RequestParam(required = false) Boolean failed,
                                                  @RequestParam(required = false) UUID paymentId,
                                                  @RequestParam(required = false) Long before,
                                                  @RequestParam(required = false) Integer limit,
                                                  Authentication merchant) {
        return deliveries.list(merchant.getName(), type, failed, paymentId, before, limit);
    }

    /** Every attempt at one event, oldest first. */
    @GetMapping("/deliveries/{eventId}")
    public java.util.List<WebhookDeliveryLog.Delivery> event(@PathVariable String eventId, Authentication merchant) {
        return deliveries.event(merchant.getName(), eventId);
    }

    /** 200 either way; {@code delivered} says whether the endpoint accepted it. 429 past the per-minute limit. */
    @PostMapping("/deliveries/{eventId}/redeliver")
    public WebhookDeliveryService.Redelivery redeliver(@PathVariable String eventId, Authentication merchant) {
        return deliveries.redeliver(merchant.getName(), eventId, Actor.of(merchant));
    }
}
