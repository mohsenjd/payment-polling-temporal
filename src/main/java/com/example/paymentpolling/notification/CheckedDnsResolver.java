package com.example.paymentpolling.notification;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import org.apache.hc.client5.http.DnsResolver;

/**
 * The webhook client's DNS resolver: the addresses it returns are the ones the client connects to, and it refuses
 * a name that resolves to any local, private or internal address ({@link CallbackUrlPolicy#isBlocked}). So the check
 * covers the actual connection: a DNS server that answers "public" to the policy check and "10.0.0.5" a moment later
 * (DNS rebinding) gets nowhere. Only the configured default callback host (the demo's fake merchant) is exempt.
 */
final class CheckedDnsResolver implements DnsResolver {

    /** How names are looked up; replaceable in tests. */
    interface Lookup {
        InetAddress[] all(String host) throws UnknownHostException;
    }

    /** The name resolved to an address the server must not call. */
    static final class BlockedAddressException extends UnknownHostException {
        BlockedAddressException(String host) {
            super(host + " resolves to a local, private or internal address");
        }
    }

    private final Lookup lookup;
    private final String trustedHost;

    CheckedDnsResolver(Lookup lookup, String trustedHost) {
        this.lookup = lookup;
        this.trustedHost = trustedHost == null ? null : trustedHost.toLowerCase(Locale.ROOT);
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] all = lookup.all(host);
        if (all.length == 0) {
            throw new UnknownHostException(host);
        }
        if (!host.toLowerCase(Locale.ROOT).equals(trustedHost)) {
            for (InetAddress a : all) {
                if (CallbackUrlPolicy.isBlocked(a)) {
                    throw new BlockedAddressException(host);
                }
            }
        }
        return all;
    }

    @Override
    public String resolveCanonicalHostname(String host) {
        return host; // never a reverse lookup: certificates are checked against the name in the URL
    }
}
