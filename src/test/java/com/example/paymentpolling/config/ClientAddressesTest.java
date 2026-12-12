package com.example.paymentpolling.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** Which address a request counts against. */
class ClientAddressesTest {

    private static MockHttpServletRequest from(String peer, String... forwardedFor) {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr(peer);
        for (String h : forwardedFor) {
            request.addHeader("X-Forwarded-For", h);
        }
        return request;
    }

    @Test
    void withoutTrustedProxiesTheHeaderIsIgnored() {
        var addresses = new ClientAddresses(List.of());
        assertThat(addresses.of(from("198.51.100.4", "203.0.113.7"))).isEqualTo("198.51.100.4");
    }

    @Test
    void aClientCantPickItsAddressByWritingTheHeader() {
        var addresses = new ClientAddresses(List.of("10.0.0.0/8"));
        // Not from our proxy: whatever it says about itself is ignored.
        assertThat(addresses.of(from("198.51.100.4", "203.0.113.7"))).isEqualTo("198.51.100.4");
        // Through our proxy: the client wrote "1.1.1.1", the proxy appended the address it really saw.
        assertThat(addresses.of(from("10.0.0.5", "1.1.1.1, 198.51.100.4"))).isEqualTo("198.51.100.4");
    }

    @Test
    void skipsEveryTrustedHopFromTheRight() {
        var addresses = new ClientAddresses(List.of("10.0.0.0/8", "192.168.1.10"));
        assertThat(addresses.of(from("10.0.0.5", "198.51.100.4, 192.168.1.10", "10.2.3.4"))).isEqualTo("198.51.100.4");
        assertThat(addresses.of(from("10.0.0.5", "10.9.9.9"))).isEqualTo("10.9.9.9"); // only proxies: the leftmost
        assertThat(addresses.of(from("10.0.0.5"))).isEqualTo("10.0.0.5"); // no header: the proxy itself
    }

    @Test
    void ipv6AndJunk() {
        var addresses = new ClientAddresses(List.of("::1", "127.0.0.1"));
        assertThat(addresses.of(from("::1", "2001:db8::7"))).isEqualTo("2001:db8::7");
        // Not an address: never sent to DNS, and counted against the proxy, so junk can't buy a fresh bucket.
        assertThat(addresses.of(from("127.0.0.1", "evil.example.com"))).isEqualTo("127.0.0.1");
        assertThat(addresses.of(from("127.0.0.1", "1.2.3.999"))).isEqualTo("127.0.0.1");
        assertThat(addresses.of(from("::1", "2001:db8::7, junk"))).isEqualTo("::1");
    }
}
