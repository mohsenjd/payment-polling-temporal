package com.example.paymentpolling.merchant;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import com.example.paymentpolling.config.ApiKeyExpiryProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Revokes API keys that have not been used for {@code demo.api-key-expiry.unused-after}. Off by default. A key
 * never used counts from its creation. Each merchant is locked while it is handled (as in a manual revoke), and its
 * last working key is left alone, so a quiet merchant is never locked out; that is logged instead.
 */
@Service
public class ApiKeyExpiry {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyExpiry.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AuditTrail audit;
    private final ApiKeyExpiryProperties props;
    private final Counter expired;

    public ApiKeyExpiry(JdbcClient jdbc, TransactionTemplate tx, AuditTrail audit, ApiKeyExpiryProperties props,
                        MeterRegistry registry) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.props = props;
        this.expired = Counter.builder("merchant.api.keys.expired")
                .description("API keys revoked because nobody used them").register(registry);
    }

    @Scheduled(initialDelayString = "${demo.api-key-expiry.check-interval}", fixedDelayString = "${demo.api-key-expiry.check-interval}")
    public void sweep() {
        if (!props.enabled()) {
            return;
        }
        try {
            expire(Instant.now());
        } catch (RuntimeException e) {
            log.warn("API key expiry check failed: {}", e.toString());
        }
    }

    /** Returns how many keys were revoked. */
    public int expire(Instant now) {
        if (!props.enabled()) {
            return 0;
        }
        Timestamp cutoff = Timestamp.from(now.minus(props.unusedAfter()));
        List<String> merchants = jdbc.sql("""
                        select distinct merchant_id from merchant_api_keys
                         where revoked_at is null and coalesce(last_used_at, created_at) < :cutoff""")
                .param("cutoff", cutoff).query(String.class).list();
        int total = 0;
        for (String merchant : merchants) {
            total += tx.execute(s -> expireFor(merchant, cutoff, now));
        }
        return total;
    }

    private int expireFor(String merchantId, Timestamp cutoff, Instant now) {
        jdbc.sql("select id from merchants where id = ? for update").param(merchantId).query(String.class).optional();
        record Key(UUID id, String prefix, Timestamp lastUsed) { }
        List<Key> stale = jdbc.sql("""
                        select id, key_prefix, coalesce(last_used_at, created_at) as last_used
                          from merchant_api_keys
                         where merchant_id = :m and revoked_at is null and coalesce(last_used_at, created_at) < :cutoff
                         order by 3, id""")
                .param("m", merchantId).param("cutoff", cutoff)
                .query((rs, n) -> new Key(rs.getObject("id", UUID.class), rs.getString("key_prefix"), rs.getTimestamp("last_used")))
                .list();
        int active = jdbc.sql("select count(*) from merchant_api_keys where merchant_id = ? and revoked_at is null")
                .param(merchantId).query(Integer.class).single();
        int revoked = 0;
        for (Key k : stale) {
            if (active - revoked <= 1) {
                log.warn("Merchant {} has not used its last API key {} since {}: left in place so it is not locked out",
                        merchantId, k.prefix(), k.lastUsed().toInstant());
                break;
            }
            String reason = "not used since " + k.lastUsed().toInstant() + " (limit " + props.unusedAfter() + ")";
            jdbc.sql("""
                            update merchant_api_keys set revoked_at = :now, revoked_by = :by, revoke_reason = :reason
                             where id = :id and revoked_at is null""")
                    .param("now", Timestamp.from(now)).param("by", Actor.SYSTEM.name()).param("reason", reason)
                    .param("id", k.id()).update();
            audit.record(AuditEvent.of(Actor.SYSTEM, AuditAction.API_KEY_REVOKED).merchant(merchantId).subject(k.id())
                    .detail("prefix", k.prefix()).detail("reason", reason).detail("setting", "demo.api-key-expiry"));
            expired.increment();
            revoked++;
        }
        return revoked;
    }
}
