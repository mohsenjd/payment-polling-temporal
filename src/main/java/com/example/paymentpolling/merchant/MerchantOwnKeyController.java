package com.example.paymentpolling.merchant;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.merchant.MerchantKeyService.CreatedKey;
import com.example.paymentpolling.merchant.MerchantKeyService.KeyView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * A merchant's own API keys, by API key (the merchant comes from the key, never from the path): list, create and
 * revoke, so a key can be rotated without asking ops. Same rules as ops' endpoints: at most 5 active keys, a grace
 * period of up to 7 days, and the last working key can't be revoked (there is no {@code force} here: locking
 * yourself out is for ops to do on request). Audited with the merchant as the actor; a key's id from another
 * merchant is a 404.
 */
@RestController
@RequestMapping("/api/keys")
public class MerchantOwnKeyController {

    private final MerchantKeyService keys;

    public MerchantOwnKeyController(MerchantKeyService keys) {
        this.keys = keys;
    }

    public record CreateKeyRequest(@NotBlank @Size(max = 100) String name) {
    }

    public record RevokeKeyRequest(@PositiveOrZero @Max(10080) Integer graceMinutes, @Size(max = 500) String reason) {
    }

    @GetMapping
    public List<KeyView> list(Authentication merchant) {
        return keys.list(merchant.getName());
    }

    /** 201 with the new key, shown only now. */
    @PostMapping
    public ResponseEntity<CreatedKey> create(@Valid @RequestBody CreateKeyRequest req, Authentication merchant) {
        CreatedKey created = keys.create(merchant.getName(), req.name(), Actor.of(merchant));
        return ResponseEntity.created(URI.create("/api/keys")).cacheControl(CacheControl.noStore()).body(created);
    }

    /** Stops the key working now, or after {@code graceMinutes} (so the one in use can be replaced first). */
    @PostMapping("/{keyId}/revoke")
    public KeyView revoke(@PathVariable UUID keyId, @Valid @RequestBody(required = false) RevokeKeyRequest req,
                          Authentication merchant) {
        Duration grace = Duration.ofMinutes(req == null || req.graceMinutes() == null ? 0 : req.graceMinutes());
        return keys.revoke(merchant.getName(), keyId, grace, req == null ? null : req.reason(), false, Actor.of(merchant));
    }
}
