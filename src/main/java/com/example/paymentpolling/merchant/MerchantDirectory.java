package com.example.paymentpolling.merchant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Finds the merchant an API key belongs to. Keys are looked up by their hash; the table never holds a key.
 * Read on every request, not cached, so a revoked key stops working at once.
 */
@Component
public class MerchantDirectory {

    /** last_used_at is for people deciding whether a key can go, so minute precision is plenty. */
    static final Duration LAST_USED_PRECISION = Duration.ofMinutes(1);

    private final JdbcClient jdbc;
    private final Clock clock;
    private final Map<UUID, Instant> lastRecordedUse = new ConcurrentHashMap<>();

    @Autowired
    public MerchantDirectory(JdbcClient jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    MerchantDirectory(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public record ApiKeyMatch(UUID keyId, String merchantId) {
    }

    public Optional<ApiKeyMatch> merchantForApiKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank() || apiKey.length() > 512) {
            return Optional.empty();
        }
        Optional<ApiKeyMatch> match = jdbc.sql("""
                        select id, merchant_id from merchant_api_keys
                        where key_hash = ? and (revoked_at is null or revoked_at > now())""")
                .param(hash(apiKey))
                .query((rs, row) -> new ApiKeyMatch(rs.getObject("id", UUID.class), rs.getString("merchant_id")))
                .optional();
        match.ifPresent(m -> recordUse(m.keyId()));
        return match;
    }

    /** Writes last_used_at at most once a minute per key (per app instance), not on every request. */
    private void recordUse(UUID keyId) {
        Instant now = clock.instant();
        Instant last = lastRecordedUse.get(keyId);
        if (last != null && last.plus(LAST_USED_PRECISION).isAfter(now)) {
            return;
        }
        lastRecordedUse.put(keyId, now);
        jdbc.sql("update merchant_api_keys set last_used_at = ? where id = ?")
                .param(java.sql.Timestamp.from(now)).param(keyId).update();
    }

    public static String hash(String apiKey) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
