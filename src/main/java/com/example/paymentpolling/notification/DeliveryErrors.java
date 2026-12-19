package com.example.paymentpolling.notification;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;
import org.springframework.web.client.RestClientResponseException;

/**
 * What a merchant is told about a failed delivery: a fixed category, never the exception's own text. Raw messages
 * can carry internal details (addresses, class names) and, by telling "refused" from "timed out" in detail, help
 * someone map what a URL can reach.
 */
public final class DeliveryErrors {

    public static final String NOT_ALLOWED = "Your callback URL may not be called: it must be a public http(s) address";
    public static final String HELD = "Not sent: your endpoint is paused after failing for days. A successful test"
            + " webhook (POST /api/webhook/test) resumes it, and what was held is then sent";
    public static final String SUPERSEDED = "Not sent: what this event said has changed since it was held; the newer"
            + " event is sent instead";
    public static final String CANT_SIGN = "We could not sign this webhook; the problem is on our side and has been reported";

    private DeliveryErrors() {
    }

    public static String describe(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof RestClientResponseException r) {
                return "Your endpoint answered " + r.getStatusCode().value();
            }
            if (t instanceof CallbackUrlPolicy.UnsafeCallbackUrlException || t instanceof CheckedDnsResolver.BlockedAddressException) {
                return NOT_ALLOWED;
            }
            if (t instanceof WebhookSecrets.CannotSignException) {
                return CANT_SIGN;
            }
            if (t instanceof UnknownHostException) {
                return "Your endpoint's host name does not resolve";
            }
            if (t instanceof SocketTimeoutException || t instanceof org.apache.hc.client5.http.ConnectTimeoutException) {
                return "Your endpoint did not answer in time";
            }
            if (t instanceof ConnectException || t instanceof NoRouteToHostException) {
                return "Could not connect to your endpoint";
            }
            if (t instanceof SSLException) {
                return "TLS failed: check your endpoint's certificate";
            }
        }
        return "Delivery failed";
    }
}
