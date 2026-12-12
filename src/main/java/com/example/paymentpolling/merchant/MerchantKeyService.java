package com.example.paymentpolling.merchant;

import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.Actor;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Merchant API keys, for ops: create, list, revoke. Rotation without downtime = create a new key, let the merchant
 * switch, then revoke the old one (at once, or with a grace period). The new key is returned once, at creation;
 * only its hash is kept.
 */
@Service
public class MerchantKeyService {

    public static final int MAX_ACTIVE_KEYS = 5;
    public static final Duration MAX_GRACE = Duration.ofDays(7);
    static final String KEY_PREFIX = "pk_";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    private final AuditTrail audit;

    public MerchantKeyService(JdbcClient jdbc, TransactionTemplate tx, AuditTrail audit) {
        this.audit = audit;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** A key as ops see it: never the key itself. {@code active}: it works right now. */
    public record KeyView(UUID id, String merchantId, String name, String prefix, Instant createdAt, String createdBy,
                          Instant lastUsedAt, Instant revokedAt, String revokedBy, String revokeReason, boolean active) {
    }

    /** {@code key} is shown this once. */
    public record CreatedKey(KeyView keyInfo, String key) {
    }

    public static class UnknownMerchantException extends RuntimeException {
        public UnknownMerchantException(String merchantId) {
            super("No merchant " + merchantId);
        }
    }

    public static class UnknownKeyException extends RuntimeException {
        public UnknownKeyException(String merchantId, UUID keyId) {
            super("Merchant " + merchantId + " has no key " + keyId);
        }
    }

    /** The request conflicts with the merchant's keys as they are (409). */
    public static class KeyConflictException extends RuntimeException {
        public KeyConflictException(String message) {
            super(message);
        }
    }

    public List<KeyView> list(String merchantId) {
        requireMerchant(merchantId, false);
        return jdbc.sql("select * from merchant_api_keys where merchant_id = ? order by created_at, id")
                .param(merchantId).query(MerchantKeyService::view).list();
    }

    public CreatedKey create(String merchantId, String name, Actor actor) {
        String createdBy = actor.name();
        return tx.execute(s -> {
            requireMerchant(merchantId, true);
            if (activeKeys(merchantId) >= MAX_ACTIVE_KEYS) {
                throw new KeyConflictException("Merchant " + merchantId + " already has " + MAX_ACTIVE_KEYS
                        + " active keys: revoke one first");
            }
            String key = newKey();
            UUID id = UUID.randomUUID();
            jdbc.sql("""
                            insert into merchant_api_keys (id, merchant_id, name, key_hash, key_prefix, created_by)
                            values (?, ?, ?, ?, ?, ?)""")
                    .params(id, merchantId, name.strip(), MerchantDirectory.hash(key), key.substring(0, 11), createdBy)
                    .update();
            KeyView created = find(merchantId, id);
            audit.record(AuditEvent.of(actor, AuditAction.API_KEY_CREATED).merchant(merchantId).subject(id)
                    .detail("name", created.name()).detail("prefix", created.prefix())); // never the key
            return new CreatedKey(created, key);
        });
    }

    /**
     * Stops the key working after {@code grace} (zero: now). Refused for the merchant's last working key unless
     * {@code force}: that would lock the merchant out (in an emergency that may be what you want).
     */
    public KeyView revoke(String merchantId, UUID keyId, Duration grace, String reason, boolean force, Actor actor) {
        String revokedBy = actor.name();
        return tx.execute(s -> {
            requireMerchant(merchantId, true); // locks the merchant: two revokes can't both see the other key as active
            KeyView key = find(merchantId, keyId);
            if (key.revokedAt() != null) {
                throw new KeyConflictException("Key " + keyId + " is already revoked (from " + key.revokedAt() + ")");
            }
            if (!force && activeKeys(merchantId) <= 1) {
                throw new KeyConflictException("This is merchant " + merchantId + "'s last working key: create a new "
                        + "one first, or pass force=true to lock the merchant out");
            }
            jdbc.sql("""
                            update merchant_api_keys set revoked_at = now() + make_interval(secs => ?),
                                   revoked_by = ?, revoke_reason = ?
                            where id = ? and revoked_at is null""")
                    .params(grace.toSeconds(), revokedBy, reason == null || reason.isBlank() ? null : reason.strip(), keyId)
                    .update();
            KeyView revoked = find(merchantId, keyId);
            audit.record(AuditEvent.of(actor, AuditAction.API_KEY_REVOKED).merchant(merchantId).subject(keyId)
                    .detail("prefix", revoked.prefix()).detail("graceMinutes", grace.toMinutes())
                    .detail("effectiveAt", revoked.revokedAt().toString()).detail("forced", force ? true : null)
                    .detail("reason", revoked.revokeReason()));
            return revoked;
        });
    }

    /** Keys that work now and won't stop working: the ones a revocation would leave the merchant with. */
    private int activeKeys(String merchantId) {
        return jdbc.sql("select count(*) from merchant_api_keys where merchant_id = ? and revoked_at is null")
                .param(merchantId).query(Integer.class).single();
    }

    private KeyView find(String merchantId, UUID keyId) {
        return jdbc.sql("select * from merchant_api_keys where merchant_id = ? and id = ?")
                .params(merchantId, keyId).query(MerchantKeyService::view).optional()
                .orElseThrow(() -> new UnknownKeyException(merchantId, keyId));
    }

    private void requireMerchant(String merchantId, boolean lock) {
        boolean exists = jdbc.sql("select id from merchants where id = ?" + (lock ? " for update" : ""))
                .param(merchantId).query(String.class).optional().isPresent();
        if (!exists) {
            throw new UnknownMerchantException(merchantId);
        }
    }

    /** {@code pk_} + 256 random bits, URL-safe: long enough that a fast hash is safe to store. */
    static String newKey() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static KeyView view(ResultSet rs, int row) throws SQLException {
        Instant revokedAt = instant(rs.getTimestamp("revoked_at"));
        return new KeyView(rs.getObject("id", UUID.class), rs.getString("merchant_id"), rs.getString("name"),
                rs.getString("key_prefix"), instant(rs.getTimestamp("created_at")), rs.getString("created_by"),
                instant(rs.getTimestamp("last_used_at")), revokedAt, rs.getString("revoked_by"),
                rs.getString("revoke_reason"), revokedAt == null || revokedAt.isAfter(Instant.now()));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
