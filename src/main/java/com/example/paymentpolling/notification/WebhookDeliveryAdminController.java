package com.example.paymentpolling.notification;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/** Ops: the same delivery log as a merchant sees, for any merchant (support answering "we never got it"). */
@RestController
@RequestMapping("/api/admin/webhook-deliveries/{merchantId}")
public class WebhookDeliveryAdminController {

    private final WebhookDeliveryService deliveries;

    public WebhookDeliveryAdminController(WebhookDeliveryService deliveries) {
        this.deliveries = deliveries;
    }

    @GetMapping
    public WebhookDeliveryService.Page list(@PathVariable String merchantId,
                                            @RequestParam(required = false) String type,
                                            @RequestParam(required = false) Boolean failed,
                                            @RequestParam(required = false) UUID paymentId,
                                            @RequestParam(required = false) Long before,
                                            @RequestParam(required = false) Integer limit) {
        return deliveries.list(merchantId, type, failed, paymentId, before, limit);
    }

    @GetMapping("/{eventId}")
    public List<WebhookDeliveryLog.Delivery> event(@PathVariable String merchantId, @PathVariable String eventId) {
        return deliveries.event(merchantId, eventId);
    }
}
