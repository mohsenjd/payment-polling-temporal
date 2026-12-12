package com.example.paymentpolling.audit;

import org.springframework.security.core.Authentication;

/** Who did something: an ops user (HTTP Basic) or a merchant (by API key). */
public record Actor(Type type, String name) {

    public enum Type { OPS, MERCHANT }

    public static Actor of(Authentication caller) {
        boolean ops = caller.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_OPS"));
        return new Actor(ops ? Type.OPS : Type.MERCHANT, caller.getName());
    }

    /** "merchant m_123" or "ops user ops", as reasons and log lines put it. */
    public String describe() {
        return (type == Type.OPS ? "ops user " : "merchant ") + name;
    }
}
