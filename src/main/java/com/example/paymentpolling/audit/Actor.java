package com.example.paymentpolling.audit;

import org.springframework.security.core.Authentication;

/** Who did something: an ops user (HTTP Basic), a merchant (by API key), the payment provider, or the app itself. */
public record Actor(Type type, String name) {

    public enum Type { OPS, MERCHANT, PROVIDER, SYSTEM }

    /** The payment provider, e.g. charging a payment back on its settlement report. */
    public static final Actor PROVIDER = new Actor(Type.PROVIDER, "provider");

    /** The app on its own, e.g. pausing a webhook endpoint that has failed for days. */
    public static final Actor SYSTEM = new Actor(Type.SYSTEM, "system");

    public static Actor of(Authentication caller) {
        boolean ops = caller.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_OPS"));
        return new Actor(ops ? Type.OPS : Type.MERCHANT, caller.getName());
    }

    /** "merchant m_123", "ops user ops" or "provider", as reasons and log lines put it. */
    public String describe() {
        return switch (type) {
            case OPS -> "ops user " + name;
            case MERCHANT -> "merchant " + name;
            case PROVIDER, SYSTEM -> name;
        };
    }
}
