package com.example.paymentpolling.watchdog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.paymentpolling.config.WatchdogProperties;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The outside dead man's switch: pinged once per heartbeat, never fails the heartbeat, off when not configured. */
class ExternalPingTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String serve(int status, AtomicInteger hits) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ping/abc", ex -> {
            hits.incrementAndGet();
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/ping/abc";
    }

    private static ExternalPing ping(String url, SimpleMeterRegistry reg) {
        return new ExternalPing(new WatchdogProperties(Duration.ofMinutes(5), Duration.ofSeconds(30), "a@b.test", url), reg);
    }

    private static double count(SimpleMeterRegistry reg, String result) {
        return reg.get("watchdog.external.pings").tag("result", result).counter().count();
    }

    @Test
    void everyHeartbeatIsForwarded() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        ExternalPing p = ping(serve(200, hits), reg);
        assertThat(p.enabled()).isTrue();
        p.ping();
        p.ping();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(count(reg, "ok")).isEqualTo(2));
        assertThat(hits).hasValue(2);
    }

    @Test
    void aFailingOrUnreachableServiceIsCountedAndNeverThrows() throws Exception {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        ping(serve(500, new AtomicInteger()), reg).ping();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(count(reg, "failed")).isEqualTo(1));
        server.stop(0);
        String dead = "http://127.0.0.1:" + server.getAddress().getPort() + "/ping/abc";
        SimpleMeterRegistry reg2 = new SimpleMeterRegistry();
        ping(dead, reg2).ping();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(count(reg2, "failed")).isEqualTo(1));
    }

    @Test
    void offWhenNoUrlIsSet() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        ExternalPing p = ping("", reg);
        assertThat(p.enabled()).isFalse();
        p.ping();
        assertThat(count(reg, "ok") + count(reg, "failed")).isZero();
    }
}
