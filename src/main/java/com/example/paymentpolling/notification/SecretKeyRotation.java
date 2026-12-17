package com.example.paymentpolling.notification;

import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rotating the key that encrypts merchants' webhook secrets: which keys still encrypt how many secrets, and
 * re-encrypting them all under the current key so an old one can be removed from the configuration.
 */
@Service
public class SecretKeyRotation {

    static final int BATCH = 100;

    private static final Logger log = LoggerFactory.getLogger(SecretKeyRotation.class);

    private final MerchantWebhookStore store;
    private final SecretCipher cipher;
    private final AuditTrail audit;
    private final TransactionTemplate tx;

    public SecretKeyRotation(MerchantWebhookStore store, WebhookSecrets secrets, AuditTrail audit, TransactionTemplate tx,
                             MeterRegistry registry) {
        this.store = store;
        this.cipher = secrets.cipher();
        this.audit = audit;
        this.tx = tx;
        Gauge.builder("webhook.secrets.unreadable", this, r -> r.unreadableActive())
                .description("Active merchant webhook secrets encrypted with a key that is not configured")
                .register(registry);
    }

    /**
     * @param configured whether this app has the key (false: those secrets can't be read)
     */
    public record KeyUse(String keyId, boolean current, boolean configured, int active, int retired) {
    }

    /** {@code removable}: configured keys no secret uses any more, safe to take out of the configuration. */
    public record Status(String currentKeyId, List<KeyUse> keys, List<String> removable) {
    }

    /** {@code failed}: secrets under a key that isn't configured (or that don't decrypt), left as they were. */
    public record Result(int reEncrypted, int failed, List<UUID> failedIds, Status status) {
    }

    public Status status() {
        List<MerchantWebhookStore.KeyCount> counts = store.countByKey();
        List<KeyUse> keys = new ArrayList<>();
        for (String id : cipher.keyIds().stream().sorted().toList()) {
            var c = counts.stream().filter(k -> k.keyId().equals(id)).findFirst();
            keys.add(new KeyUse(id, id.equals(cipher.currentKeyId()), true, c.map(MerchantWebhookStore.KeyCount::active).orElse(0),
                    c.map(MerchantWebhookStore.KeyCount::retired).orElse(0)));
        }
        counts.stream().filter(k -> !cipher.keyIds().contains(k.keyId()))
                .forEach(k -> keys.add(new KeyUse(k.keyId(), false, false, k.active(), k.retired())));
        List<String> removable = keys.stream()
                .filter(k -> k.configured() && !k.current() && k.active() == 0 && k.retired() == 0)
                .map(KeyUse::keyId).toList();
        return new Status(cipher.currentKeyId(), keys, removable);
    }

    /**
     * Re-encrypts every secret not under the current key, a batch per transaction with its rows locked, so a secret
     * created or retired meanwhile is neither lost nor overwritten. Safe to run again (or twice at once): rows
     * already under the current key are skipped.
     */
    public Result reEncrypt(Actor actor) {
        String keep = "v2:" + cipher.currentKeyId() + ":";
        int done = 0;
        List<UUID> failed = new ArrayList<>();
        UUID after = null;
        while (true) {
            UUID from = after;
            List<MerchantWebhookStore.StoredSecret> batch = tx.execute(s -> {
                List<MerchantWebhookStore.StoredSecret> rows = store.lockNotEncryptedAs(keep, from, BATCH);
                for (var row : rows) {
                    try {
                        String secret = cipher.decrypt(row.merchantId(), row.ciphertext());
                        store.replaceCiphertext(row.id(), cipher.encrypt(row.merchantId(), secret));
                    } catch (RuntimeException e) {
                        failed.add(row.id());
                        log.warn("Webhook secret {} of {} not re-encrypted: {}", row.id(), row.merchantId(), e.getMessage());
                    }
                }
                return rows;
            });
            if (batch.isEmpty()) {
                break;
            }
            done += batch.size();
            after = batch.get(batch.size() - 1).id();
        }
        int reEncrypted = done - failed.size();
        Status status = status();
        tx.executeWithoutResult(s -> audit.record(AuditEvent.of(actor, AuditAction.WEBHOOK_SECRETS_REENCRYPTED)
                .detail("keyId", cipher.currentKeyId()).detail("reEncrypted", reEncrypted).detail("failed", failed.size())));
        log.info("Re-encrypted {} webhook secret(s) under key '{}', {} failed", reEncrypted, cipher.currentKeyId(), failed.size());
        return new Result(reEncrypted, failed.size(), List.copyOf(failed), status);
    }

    /** Says at startup which merchants' secrets this app can't read, and what is left under old keys. */
    @EventListener(ApplicationReadyEvent.class)
    public void checkAtStartup() {
        for (KeyUse k : status().keys()) {
            if (!k.configured() && k.active() > 0) {
                log.error("{} active webhook secret(s) are encrypted with key '{}', which is not configured: their webhooks "
                        + "will fail until it is added back to demo.merchant.secret-encryption-keys. Merchants: {}",
                        k.active(), k.keyId(), store.merchantsWithKey(k.keyId()));
            } else if (k.configured() && !k.current() && k.active() + k.retired() > 0) {
                log.info("{} webhook secret(s) are still encrypted with the previous key '{}': "
                        + "POST /api/admin/webhook-secrets/re-encrypt moves them to '{}'", k.active() + k.retired(), k.keyId(),
                        cipher.currentKeyId());
            }
        }
    }

    private double unreadableActive() {
        return store.countByKey().stream().filter(k -> !cipher.keyIds().contains(k.keyId()))
                .mapToInt(MerchantWebhookStore.KeyCount::active).sum();
    }
}
