package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.paymentpolling.merchant.ApiKeyExpiry;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Keys unused for longer than {@code demo.api-key-expiry.unused-after} are revoked; a merchant's last key never is. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {
        "spring.temporal.test-server.enabled=true",
        "demo.settlement.daily-run=false",
        "demo.api-key-expiry.unused-after=30d",
})
class ApiKeyExpiryIntegrationTest {

    @Autowired ApiKeyExpiry expiry;
    @Autowired JdbcClient jdbc;

    private UUID key(String merchant, String usedDaysAgo, int createdDaysAgo) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        insert into merchant_api_keys (id, merchant_id, name, key_hash, key_prefix, created_by, created_at, last_used_at)
                        values (:id, :m, 'k', :hash, 'pk_test', 'test', now() - make_interval(days => :c),
                                case when :u::int is null then null else now() - make_interval(days => :u::int) end)""")
                .param("id", id).param("m", merchant).param("hash", id.toString().replace("-", "") + id.toString().replace("-", ""))
                .param("c", createdDaysAgo).param("u", usedDaysAgo == null ? null : Integer.valueOf(usedDaysAgo), java.sql.Types.INTEGER)
                .update();
        return id;
    }

    private boolean revoked(UUID id) {
        return jdbc.sql("select revoked_at is not null from merchant_api_keys where id = ?").param(id).query(Boolean.class).single();
    }

    @Test
    void unusedKeysAreRevokedAndAuditedButTheLastKeyStays() {
        UUID longUnused = key("m_expiry", "100", 200);
        UUID neverUsed = key("m_expiry", null, 100);
        UUID recent = key("m_expiry", "10", 200);
        // the merchant's seeded test key was created now: still fresh

        // A merchant whose only key is old: quiet, not abandoned, so it keeps working.
        jdbc.sql("update merchant_api_keys set created_at = now() - interval '100 days' where merchant_id = 'm_expiry_idle'").update();

        assertThat(expiry.expire(Instant.now())).isEqualTo(2);

        assertThat(revoked(longUnused)).isTrue();
        assertThat(revoked(neverUsed)).isTrue();
        assertThat(revoked(recent)).isFalse();
        assertThat(jdbc.sql("select count(*) from merchant_api_keys where merchant_id = 'm_expiry_idle' and revoked_at is null")
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("select revoked_by from merchant_api_keys where id = ?").param(longUnused).query(String.class).single())
                .isEqualTo("system");
        assertThat(jdbc.sql("select count(*) from audit_events where action = 'API_KEY_REVOKED' and subject_id = ? and actor_type = 'SYSTEM'")
                .param(longUnused.toString()).query(Integer.class).single()).isEqualTo(1);

        // Safe to run again: nothing left to do.
        assertThat(expiry.expire(Instant.now())).isZero();
    }
}
