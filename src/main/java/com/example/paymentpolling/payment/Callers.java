package com.example.paymentpolling.payment;

import org.springframework.security.core.Authentication;

/** Who is calling the payment API: a merchant (by API key) or ops (support, by password). */
public final class Callers {

    private Callers() {
    }

    public static boolean isOps(Authentication caller) {
        return caller.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_OPS"));
    }

    /** Ops see every merchant's payments; a merchant only its own. */
    public static boolean mayAccess(Authentication caller, String merchantId) {
        return isOps(caller) || caller.getName().equals(merchantId);
    }

    /** For reasons and the audit log: "merchant m_123" or "ops user ops". */
    public static String describe(Authentication caller) {
        return (isOps(caller) ? "ops user " : "merchant ") + caller.getName();
    }
}
