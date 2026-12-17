package com.example.paymentpolling.notification;

import com.example.paymentpolling.audit.Actor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** Ops: rotating the key that encrypts merchants' webhook secrets (see README, "Rotating the encryption key"). */
@RestController
@RequestMapping("/api/admin/webhook-secrets")
public class SecretKeyController {

    private final SecretKeyRotation rotation;

    public SecretKeyController(SecretKeyRotation rotation) {
        this.rotation = rotation;
    }

    /** Which keys encrypt how many secrets, and which configured keys nothing uses any more. */
    @GetMapping("/keys")
    public SecretKeyRotation.Status keys() {
        return rotation.status();
    }

    /** Moves every secret to the current key. 200 with what was done and what is left. */
    @PostMapping("/re-encrypt")
    public SecretKeyRotation.Result reEncrypt(Authentication ops) {
        return rotation.reEncrypt(Actor.of(ops));
    }
}
