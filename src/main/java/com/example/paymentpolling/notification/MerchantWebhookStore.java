package com.example.paymentpolling.notification;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Merchants' webhook URL and signing secrets (ciphertext only; {@link WebhookSecrets} decrypts). */
@Repository
public class MerchantWebhookStore {

    public record StoredSecret(UUID id, String merchantId, String ciphertext, Instant createdAt) {
    }

    private final JdbcClient jdbc;

    public MerchantWebhookStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<String> url(String merchantId) {
        return jdbc.sql("select webhook_url from merchants where id = ?").param(merchantId)
                .query((rs, row) -> Optional.ofNullable(rs.getString("webhook_url"))).optional().flatMap(o -> o);
    }

    public void setUrl(String merchantId, String url) {
        jdbc.sql("update merchants set webhook_url = ? where id = ?").params(url, merchantId).update();
    }

    /** Active secrets, newest first. */
    public List<StoredSecret> active(String merchantId) {
        return jdbc.sql("""
                        select id, merchant_id, ciphertext, created_at from merchant_webhook_secrets
                         where merchant_id = ? and retired_at is null order by created_at desc, id""")
                .param(merchantId)
                .query((rs, row) -> new StoredSecret(rs.getObject("id", UUID.class), rs.getString("merchant_id"),
                        rs.getString("ciphertext"), rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    public StoredSecret add(String merchantId, String ciphertext) {
        return jdbc.sql("""
                        insert into merchant_webhook_secrets (id, merchant_id, ciphertext) values (?, ?, ?)
                        returning id, merchant_id, ciphertext, created_at""")
                .params(UUID.randomUUID(), merchantId, ciphertext)
                .query((rs, row) -> new StoredSecret(rs.getObject("id", UUID.class), rs.getString("merchant_id"),
                        rs.getString("ciphertext"), rs.getTimestamp("created_at").toInstant()))
                .single();
    }

    /** True if this call retired it (it was the merchant's and active). */
    public boolean retire(String merchantId, UUID id) {
        return jdbc.sql("update merchant_webhook_secrets set retired_at = now() where id = ? and merchant_id = ? and retired_at is null")
                .params(id, merchantId).update() == 1;
    }

    /** Serializes changes to one merchant's secrets (count checks), in the caller's transaction. */
    public void lockMerchant(String merchantId) {
        jdbc.sql("select id from merchants where id = ? for update").param(merchantId).query(String.class).optional();
    }
}
