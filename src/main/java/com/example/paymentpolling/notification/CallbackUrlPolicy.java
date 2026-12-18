package com.example.paymentpolling.notification;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Decides whether the server may POST to a merchant callback URL. Callers choose that URL, so without
 * this check anyone creating a payment could make the server call internal services or cloud metadata
 * endpoints (server-side request forgery).
 *
 * <p>Checked twice: when the payment is created (fast 400) and again right before each webhook is sent,
 * because a hostname can resolve differently later. Redirects are not followed, so a public URL cannot bounce
 * the request inward. The webhook client's resolver applies {@link #isBlocked} again to the addresses it actually
 * connects to ({@link CheckedDnsResolver}), so a DNS server that answers differently between this check and the
 * connection (DNS rebinding) gets nowhere. An egress proxy that enforces the same rules is still good defence in
 * depth in production.
 *
 * <p>The configured default callback URL (the demo's fake merchant on localhost) comes from config,
 * not from callers, and is exempt.
 */
@Component
public class CallbackUrlPolicy {

    static final String PRIVATE_ADDRESS = "must not point at a local, private or internal address";

    private final boolean requireHttps;
    private final String trustedDefault;

    public CallbackUrlPolicy(@Value("${demo.merchant.require-https-callbacks:false}") boolean requireHttps,
                             @Value("${demo.default-merchant-callback-url}") String trustedDefault) {
        this.requireHttps = requireHttps;
        this.trustedDefault = trustedDefault;
    }

    /**
     * @return why the server must not call this URL, or empty if it may
     * @throws UnknownHostException if the host does not resolve (callers decide whether that is final or transient)
     */
    public Optional<String> problem(String url) throws UnknownHostException {
        if (url.equals(trustedDefault)) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            return Optional.of("is not a valid URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !(scheme.equals("http") && !requireHttps)) {
            return Optional.of(requireHttps ? "must use https" : "must use http or https");
        }
        if (uri.getRawUserInfo() != null) {
            return Optional.of("must not contain credentials");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return Optional.of("must have a host name");
        }
        String name = host.toLowerCase(Locale.ROOT).replaceAll("\\.$", "");
        if (name.equals("localhost") || name.endsWith(".localhost")) {
            return Optional.of(PRIVATE_ADDRESS);
        }
        // Also parses odd literal forms such as 2130706433 or 127.1, which are 127.0.0.1.
        for (InetAddress address : InetAddress.getAllByName(host)) {
            if (isBlocked(address)) {
                return Optional.of(PRIVATE_ADDRESS);
            }
        }
        return Optional.empty();
    }

    static boolean isBlocked(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() // 169.254/16: cloud metadata
                || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int first = b[0] & 0xff, second = b[1] & 0xff;
            return first == 0                                      // 0.0.0.0/8 "this network"
                    || (first == 100 && (second & 0xc0) == 64)     // 100.64.0.0/10 carrier-grade NAT
                    || (first == 198 && (second & 0xfe) == 18)     // 198.18.0.0/15 benchmarking
                    || first >= 240;                               // 240.0.0.0/4 reserved, broadcast
        }
        if (a instanceof Inet6Address) {
            return (b[0] & 0xfe) == 0xfc;                          // fc00::/7 unique local
        }
        return false;
    }

    /** The URL may not be called. Retrying will not change that. */
    public static class UnsafeCallbackUrlException extends RuntimeException {
        public UnsafeCallbackUrlException(String message) {
            super(message);
        }
    }
}
