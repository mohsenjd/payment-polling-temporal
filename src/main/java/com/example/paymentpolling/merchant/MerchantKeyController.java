package com.example.paymentpolling.merchant;

import com.example.paymentpolling.merchant.MerchantKeyService.CreatedKey;
import com.example.paymentpolling.merchant.MerchantKeyService.KeyView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.security.Principal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Ops endpoints for merchant API keys (ops account, see SecurityConfig). Every create and revoke is logged to
 * {@code audit} with who did it; the key itself is never logged.
 */
@RestController
@RequestMapping("/api/admin/merchants/{merchantId}/keys")
public class MerchantKeyController {

    private static final Logger audit = LoggerFactory.getLogger("audit");

    private final MerchantKeyService keys;

    public MerchantKeyController(MerchantKeyService keys) {
        this.keys = keys;
    }

    public record CreateKeyRequest(@NotBlank @Size(max = 100) String name) {
    }

    /** {@code graceMinutes}: how long the key keeps working (0, the default: stops now; at most 7 days). */
    public record RevokeKeyRequest(@PositiveOrZero @Max(10080) Integer graceMinutes, @Size(max = 500) String reason) {
    }

    @GetMapping
    public List<KeyView> list(@PathVariable String merchantId) {
        return keys.list(merchantId);
    }

    @PostMapping
    public ResponseEntity<CreatedKey> create(@PathVariable String merchantId, @Valid @RequestBody CreateKeyRequest req,
                                             Principal user) {
        CreatedKey created = keys.create(merchantId, req.name(), user.getName());
        audit.info("{} created API key {} ({}, \"{}\") for merchant {}", user.getName(), created.keyInfo().id(),
                created.keyInfo().prefix(), created.keyInfo().name(), merchantId);
        return ResponseEntity.created(URI.create("/api/admin/merchants/" + merchantId + "/keys"))
                .cacheControl(CacheControl.noStore()) // the only time the key is shown: keep it out of caches
                .body(created);
    }

    @PostMapping("/{keyId}/revoke")
    public KeyView revoke(@PathVariable String merchantId, @PathVariable UUID keyId,
                          @Valid @RequestBody(required = false) RevokeKeyRequest req,
                          @RequestParam(defaultValue = "false") boolean force, Principal user) {
        Duration grace = Duration.ofMinutes(req == null || req.graceMinutes() == null ? 0 : req.graceMinutes());
        KeyView key = keys.revoke(merchantId, keyId, grace, req == null ? null : req.reason(), force, user.getName());
        audit.info("{} revoked API key {} ({}) of merchant {}, effective {}{}{}", user.getName(), keyId, key.prefix(),
                merchantId, grace.isZero() ? "now" : "in " + grace.toMinutes() + " min (" + key.revokedAt() + ")",
                force ? ", forced" : "", key.revokeReason() == null ? "" : ": " + key.revokeReason());
        return key;
    }
}
