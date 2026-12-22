package com.example.paymentpolling.watchdog;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Alertmanager's webhook receiver "heartbeat" (ops/alertmanager/alertmanager.yml) posts the firing Watchdog alert here
 * every minute, with the monitoring account (demo.security.metrics), the same one Prometheus scrapes with.
 */
@RestController
@RequestMapping("/api/watchdog")
public class WatchdogController {

    private final WatchdogService watchdog;
    private final ExternalPing externalPing;

    public WatchdogController(WatchdogService watchdog, ExternalPing externalPing) {
        this.watchdog = watchdog;
        this.externalPing = externalPing;
    }

    @PostMapping("/heartbeat")
    public ResponseEntity<Void> heartbeat(@RequestBody JsonNode notification) {
        for (JsonNode alert : notification.path("alerts")) {
            if ("Watchdog".equals(alert.path("labels").path("alertname").asText())
                    && "firing".equals(alert.path("status").asText())) {
                watchdog.heartbeat(Instant.now());
                externalPing.ping();
                return ResponseEntity.noContent().build();
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Not a firing Watchdog alert: only the heartbeat receiver should send here");
    }
}
