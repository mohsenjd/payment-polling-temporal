package com.example.paymentpolling.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import com.example.paymentpolling.merchant.MerchantNotification;

/** The webhook client connects only to addresses its own resolver checked, so DNS rebinding gets nowhere. */
class CheckedDnsResolverTest {

    private static InetAddress ip(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }

    @Test
    void refusesANameWithAnyInternalAddress() throws Exception {
        Map<String, InetAddress[]> dns = Map.of(
                "public.example", new InetAddress[]{ip("93.184.216.34")},
                "mixed.example", new InetAddress[]{ip("93.184.216.34"), ip("10.0.0.5")},
                "metadata.example", new InetAddress[]{ip("169.254.169.254")},
                "fakemerchant", new InetAddress[]{ip("127.0.0.1")});
        var resolver = new CheckedDnsResolver(dns::get, "FakeMerchant");
        assertThat(resolver.resolve("public.example")).containsExactly(ip("93.184.216.34"));
        assertThatThrownBy(() -> resolver.resolve("mixed.example")).isInstanceOf(CheckedDnsResolver.BlockedAddressException.class);
        assertThatThrownBy(() -> resolver.resolve("metadata.example")).isInstanceOf(CheckedDnsResolver.BlockedAddressException.class);
        assertThat(resolver.resolve("fakemerchant")).containsExactly(ip("127.0.0.1")); // the configured default only
        assertThat(resolver.resolveCanonicalHostname("public.example")).isEqualTo("public.example");
    }

    /**
     * The URL check passes (as when DNS answered "public" a moment ago), but the name now resolves to loopback: the
     * connection is refused by the client's resolver, and nothing reaches the server listening there. A name the
     * resolver allows (the configured default) does reach it, which shows the client really uses this resolver.
     */
    @Test
    void theClientConnectsOnlyThroughTheCheckedResolver() throws Exception {
        AtomicInteger received = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            received.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            CallbackUrlPolicy allowAll = mock(CallbackUrlPolicy.class);
            when(allowAll.problem(anyString())).thenReturn(Optional.empty());
            InetAddress[] loopback = {InetAddress.getLoopbackAddress()};
            var sender = new MerchantWebhookSender(RestClient.builder(), new ObjectMapper().findAndRegisterModules(), allowAll,
                    new WebhookSecrets(new WebhookSecrets.Properties("secret", null)), null, null,
                    "http://trusted.test:" + port + "/hook", host -> loopback);
            var event = new MerchantNotification("e-1", "webhook.test", null, "m_1", null, null, "TEST", null, Instant.now());

            assertThatThrownBy(() -> sender.send("http://rebind.test:" + port + "/hook", event))
                    .satisfies(e -> assertThat(DeliveryErrors.describe(e)).isEqualTo(DeliveryErrors.NOT_ALLOWED));
            assertThat(received).hasValue(0);

            sender.send("http://trusted.test:" + port + "/hook", event);
            assertThat(received).hasValue(1);
        } finally {
            server.stop(0);
        }
    }
}
