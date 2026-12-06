package com.example.paymentpolling.notification;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Webhook signature: {@code X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>}.
 *
 * <p>The timestamp is signed with the body, so a captured webhook can't be replayed once it is older than the
 * merchant's tolerance (5 minutes is usual). One {@code v1} is sent per active secret: during a rotation both the
 * new and the old secret sign, and the merchant accepts the request if any {@code v1} matches its own secret.
 *
 * <p>{@link #verify} is what a merchant runs; the demo's fake merchant uses it.
 */
public final class WebhookSignature {

    public static final String HEADER = "X-Signature";
    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(5);

    private WebhookSignature() {
    }

    public static String sign(String body, Instant at, List<String> secrets) {
        if (secrets.isEmpty()) {
            throw new IllegalArgumentException("No webhook secret to sign with");
        }
        long t = at.getEpochSecond();
        StringBuilder header = new StringBuilder("t=").append(t);
        for (String secret : secrets) {
            header.append(",v1=").append(hmac(secret, t, body));
        }
        return header.toString();
    }

    /** Returns empty if the signature is valid, otherwise why it isn't. */
    public static Optional<String> verify(String header, String body, String secret, Instant now, Duration tolerance) {
        if (header == null || header.isBlank()) {
            return Optional.of("missing signature");
        }
        Long t = null;
        List<String> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            int eq = part.indexOf('=');
            if (eq < 0) {
                return Optional.of("malformed signature");
            }
            String key = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (key.equals("t")) {
                try {
                    t = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    return Optional.of("malformed timestamp");
                }
            } else if (key.equals("v1")) {
                signatures.add(value);
            }
        }
        if (t == null || signatures.isEmpty()) {
            return Optional.of("malformed signature");
        }
        long age = now.getEpochSecond() - t;
        if (Math.abs(age) > tolerance.toSeconds()) {
            return Optional.of(age > 0 ? "timestamp too old (replayed?)" : "timestamp in the future");
        }
        byte[] expected = hmac(secret, t, body).getBytes(StandardCharsets.US_ASCII);
        for (String s : signatures) {
            if (MessageDigest.isEqual(expected, s.getBytes(StandardCharsets.US_ASCII))) { // constant time
                return Optional.empty();
            }
        }
        return Optional.of("signature does not match");
    }

    private static String hmac(String secret, long t, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
