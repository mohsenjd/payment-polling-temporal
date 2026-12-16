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

    public MerchantWebhookController(MerchantWebhookService service) {
        this.service = service;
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
}
