package com.example.paymentpolling.notification;

import com.example.paymentpolling.audit.Actor;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** Ops: merchants whose webhook endpoint is failing or paused, and pausing or resuming one by hand. */
@RestController
@RequestMapping("/api/admin/webhook-health")
public class WebhookHealthAdminController {

    private final WebhookHealthService health;

    public WebhookHealthAdminController(WebhookHealthService health) {
        this.health = health;
    }

    public record NoteRequest(String note) {
    }

    /** Paused first, then the longest failing; {@code ?state=FAILING|PAUSED} for one kind. */
    @GetMapping
    public List<WebhookHealthService.MerchantStatus> list(@RequestParam(required = false) String state) {
        return health.troubled(state);
    }

    @GetMapping("/{merchantId}")
    public WebhookHealthService.Status get(@PathVariable String merchantId) {
        return health.status(merchantId);
    }

    @PostMapping("/{merchantId}/pause")
    public WebhookHealthService.Status pause(@PathVariable String merchantId,
                                             @RequestBody(required = false) NoteRequest body, Authentication ops) {
        return health.pause(merchantId, Actor.of(ops), body == null ? null : body.note());
    }

    /** Held webhooks are sent at the next check, oldest first. */
    @PostMapping("/{merchantId}/resume")
    public WebhookHealthService.Status resume(@PathVariable String merchantId,
                                              @RequestBody(required = false) NoteRequest body, Authentication ops) {
        return health.resume(merchantId, Actor.of(ops), body == null ? null : body.note());
    }
}
