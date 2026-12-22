package com.example.paymentpolling.watchdog;

import com.example.paymentpolling.config.WatchdogProperties;
import com.example.paymentpolling.workflow.CallTimeouts;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Forwards each Watchdog heartbeat to an outside dead man's switch (demo.watchdog.external-ping-url). It is sent only
 * while heartbeats arrive, so the outside service raises the alarm when the pings stop, whatever the cause: alerting
 * broken, the app down, the whole host gone. That is the case the app's own email can't cover.
 *
 * <p>Fire and forget: a failing ping never fails the heartbeat. The URL is a secret, so logs name only its host.
 */
@Component
public class ExternalPing {

    private static final Logger log = LoggerFactory.getLogger(ExternalPing.class);

    private final URI url;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(CallTimeouts.CONNECT)
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Counter ok;
    private final Counter failed;

    public ExternalPing(WatchdogProperties props, MeterRegistry registry) {
        String u = props.externalPingUrl();
        this.url = u == null || u.isBlank() ? null : URI.create(u.trim());
        this.ok = Counter.builder("watchdog.external.pings").tag("result", "ok").register(registry);
        this.failed = Counter.builder("watchdog.external.pings").tag("result", "failed").register(registry);
        if (url != null) {
            log.info("Watchdog heartbeats are also sent to {}", url.getHost());
        }
    }

    public boolean enabled() {
        return url != null;
    }

    public void ping() {
        if (url == null) {
            return;
        }
        HttpRequest req = HttpRequest.newBuilder(url).timeout(CallTimeouts.READ).GET().build();
        client.sendAsync(req, HttpResponse.BodyHandlers.discarding()).whenComplete((res, err) -> {
            if (err == null && res.statusCode() / 100 == 2) {
                ok.increment();
            } else {
                failed.increment();
                log.warn("External watchdog ping to {} failed: {}", url.getHost(),
                        err != null ? err.getClass().getSimpleName() : "HTTP " + res.statusCode());
            }
        });
    }
}
