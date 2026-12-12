package com.example.paymentpolling.config;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.security.web.util.matcher.IpAddressMatcher;

/**
 * Who is calling, by network address. The TCP peer, unless that peer is one of our trusted reverse proxies: then
 * the nearest address in {@code X-Forwarded-For} that isn't a trusted proxy. Read from the right, because each
 * proxy appends the address it saw; everything to the left was written by the client and could be anything.
 */
final class ClientAddresses {

    // Only IP literals are passed to IpAddressMatcher, which would otherwise look host names up in DNS.
    private static final Pattern IPV4 = Pattern.compile("(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    private final List<IpAddressMatcher> trusted;

    ClientAddresses(List<String> trustedProxies) {
        this.trusted = trustedProxies.stream().map(String::trim).filter(s -> !s.isEmpty()).map(IpAddressMatcher::new).toList();
    }

    String of(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        if (!isTrusted(peer)) {
            return peer;
        }
        List<String> hops = new ArrayList<>();
        for (String header : Collections.list(request.getHeaders("X-Forwarded-For"))) {
            for (String hop : header.split(",")) {
                if (!hop.isBlank()) {
                    hops.add(hop.trim());
                }
            }
        }
        String client = peer;
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = hops.get(i);
            if (!isIpLiteral(hop)) {
                // Our proxy appends real addresses, so this was written by the client: count it against the last
                // trusted hop rather than let a client pick a fresh "address" (and a fresh bucket) per request.
                return client;
            }
            client = hop;
            if (!isTrusted(hop)) {
                return hop;
            }
        }
        return client; // only trusted proxies all the way: the leftmost one
    }

    private boolean isTrusted(String address) {
        if (trusted.isEmpty() || !isIpLiteral(address)) {
            return false;
        }
        try {
            for (IpAddressMatcher m : trusted) {
                if (m.matches(address)) {
                    return true;
                }
            }
        } catch (IllegalArgumentException malformed) { // e.g. ":::" passes the pattern but isn't an address
            return false;
        }
        return false;
    }

    private static boolean isIpLiteral(String s) {
        return s.length() <= 45 && (IPV4.matcher(s).matches() || IPV6.matcher(s).matches());
    }
}
