package com.example.paymentpolling.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import com.example.paymentpolling.audit.Actor;
import com.example.paymentpolling.audit.AuditAction;
import com.example.paymentpolling.audit.AuditEvent;
import com.example.paymentpolling.audit.AuditTrail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Production mode ({@code demo.production=true}, or the Spring profile {@code prod}): the app refuses to start while
 * anything from the demo setup is still in place, and lists every such setting at once. Outside production mode the
 * same list is logged as a warning, so the demo and the tests keep working.
 *
 * <p>Runs once the database is migrated (so the seeded demo API keys can be looked for) and before the web server
 * starts, so a refused start never serves a request.
 *
 * <p>The migrations seed the demo's API keys, so a fresh production database has them too, and the app could never
 * start to have them revoked. {@code demo.revoke-published-keys=true} revokes them (now, no grace period, audited as
 * the system) before the check.
 */
@Component
@DependsOn("flywayInitializer")
public class ProductionReadiness implements InitializingBean {

    static final String DEMO_ENCRYPTION_KEY = "ZGVtby1vbmx5LWtleS1uZXZlci1pbi1wcm9kLTAxMjM=";
    static final List<String> DEMO_API_KEYS = List.of("demo-key-m_123", "demo-key-m_demo", "demo-key-m_northwind");
    /** Password encodings that are slow to guess; {noop} and the rest are refused. */
    private static final List<String> STRONG_ENCODINGS = List.of("{bcrypt}", "{argon2}", "{scrypt}", "{pbkdf2}");
    private static final int MIN_SECRET_LENGTH = 32;

    private static final Logger log = LoggerFactory.getLogger(ProductionReadiness.class);

    private final Environment env;
    private final Supplier<List<String>> activeDemoKeys;
    private final IntSupplier revokePublishedKeys;
    private final java.util.function.BooleanSupplier ownsAuditTable;

    @org.springframework.beans.factory.annotation.Autowired
    public ProductionReadiness(Environment env, JdbcClient jdbc, TransactionTemplate tx, AuditTrail audit) {
        this(env, () -> activeDemoKeys(jdbc), () -> tx.execute(s -> revokePublishedKeys(jdbc, audit)),
                () -> ownsAuditTable(jdbc));
    }

    ProductionReadiness(Environment env, Supplier<List<String>> activeDemoKeys) {
        this(env, activeDemoKeys, () -> 0);
    }

    ProductionReadiness(Environment env, Supplier<List<String>> activeDemoKeys, IntSupplier revokePublishedKeys) {
        this(env, activeDemoKeys, revokePublishedKeys, () -> false);
    }

    ProductionReadiness(Environment env, Supplier<List<String>> activeDemoKeys, IntSupplier revokePublishedKeys,
                        java.util.function.BooleanSupplier ownsAuditTable) {
        this.env = env;
        this.activeDemoKeys = activeDemoKeys;
        this.revokePublishedKeys = revokePublishedKeys;
        this.ownsAuditTable = ownsAuditTable;
    }

    public static boolean isProduction(Environment env) {
        return env.getProperty("demo.production", Boolean.class, false) || env.acceptsProfiles(Profiles.of("prod"));
    }

    @Override
    public void afterPropertiesSet() {
        if (env.getProperty("demo.revoke-published-keys", Boolean.class, false)) {
            int revoked = revokePublishedKeys.getAsInt();
            if (revoked > 0) {
                log.warn("Revoked {} API key(s) published in the repository (demo.revoke-published-keys=true)", revoked);
            }
        }
        List<String> problems = problems();
        if (problems.isEmpty()) {
            return;
        }
        String list = String.join("\n  - ", problems);
        if (isProduction(env)) {
            throw new IllegalStateException("Production mode is on, but " + problems.size()
                    + " setting(s) are still the demo's, so the app will not start:\n  - " + list
                    + "\nSee the README, \"Production mode\".");
        }
        log.warn("{} setting(s) would stop the app starting in production mode (demo.production=true):\n  - {}",
                problems.size(), list);
    }

    /** Everything from the demo setup still in place; empty when the app is ready for production. */
    List<String> problems() {
        List<String> p = new ArrayList<>();
        password(p, "demo.security.ops.password");
        password(p, "demo.security.metrics.password");

        String secret = env.getProperty("demo.merchant.webhook-secret", "");
        if (secret.contains("change-me") || secret.length() < MIN_SECRET_LENGTH) {
            p.add("demo.merchant.webhook-secret is the demo value or shorter than " + MIN_SECRET_LENGTH
                    + " characters: set a long random secret");
        }
        Binder.get(env).bind("demo.merchant.webhook-secrets", Bindable.mapOf(String.class, String[].class))
                .orElse(Map.of()).forEach((merchant, secrets) -> {
                    for (String s : secrets) {
                        if (s.length() < MIN_SECRET_LENGTH) {
                            p.add("demo.merchant.webhook-secrets." + merchant + " has a secret shorter than "
                                    + MIN_SECRET_LENGTH + " characters (the demo's mid-rotation example?)");
                            break;
                        }
                    }
                });
        if (env.getProperty("demo.merchant.secret-encryption-key", "").contains("change-me")) {
            p.add("demo.merchant.secret-encryption-key is a placeholder: set 32 random bytes, base64 (openssl rand -base64 32)");
        } else if (DEMO_ENCRYPTION_KEY.equals(env.getProperty("demo.merchant.secret-encryption-key"))
                || Binder.get(env).bind("demo.merchant.secret-encryption-keys", Bindable.mapOf(String.class, String.class))
                .orElse(Map.of()).containsValue(DEMO_ENCRYPTION_KEY)) {
            p.add("demo.merchant.secret-encryption-key(s) still include the demo key, which is in the repository: add a"
                    + " new key, re-encrypt, and remove it (README, \"Rotating the encryption key\")");
        }
        if (!env.getProperty("demo.merchant.require-https-callbacks", Boolean.class, false)) {
            p.add("demo.merchant.require-https-callbacks is false: merchants' webhooks could go out unencrypted");
        }
        String callback = env.getProperty("demo.default-merchant-callback-url", "");
        if (callback.contains("/fake-merchant") || !callback.toLowerCase(Locale.ROOT).startsWith("https://")) {
            p.add("demo.default-merchant-callback-url (" + callback + ") is the demo's fake merchant or not https");
        }
        if (env.getProperty("demo.psp.base-url", "").contains("/fake-psp")) {
            p.add("demo.psp.base-url points at the built-in fake provider: set your provider's URL");
        }
        if (!"smtp".equals(env.getProperty("demo.email.mode"))) {
            p.add("demo.email.mode is not smtp: customer emails would only be written to the log");
        }
        String dbPassword = env.getProperty("spring.datasource.password", "");
        if ("payments".equals(dbPassword) || dbPassword.contains("change-me")) {
            p.add("spring.datasource.password is the demo's (" + ("payments".equals(dbPassword) ? "payments" : "a placeholder")
                    + "): set DB_PASSWORD from a secret");
        }
        if (!env.getProperty("demo.rate-limit.enabled", Boolean.class, true)) {
            p.add("demo.rate-limit.enabled is false: one merchant could flood the API and the provider");
        }
        if (!env.getProperty("demo.auth-failure-limit.enabled", Boolean.class, true)) {
            p.add("demo.auth-failure-limit.enabled is false: API keys could be guessed without limit");
        }
        for (String proxy : Binder.get(env).bind("demo.auth-failure-limit.trusted-proxies", Bindable.listOf(String.class))
                .orElse(List.of())) {
            String s = proxy.trim();
            if (s.equals("*") || s.equals("0.0.0.0/0") || s.equals("::/0") || s.equals("0.0.0.0") || s.endsWith("/0")) {
                p.add("demo.auth-failure-limit.trusted-proxies includes " + s
                        + ": any client could choose its own address with X-Forwarded-For");
            }
        }
        if (env.getProperty("demo.require-restricted-db-user", Boolean.class, false) && ownsAuditTable.getAsBoolean()) {
            p.add("the app's database user owns audit_events (or is a member of its owner), so it could drop the triggers"
                    + " that keep it append-only: connect as a restricted user (ops/db/app-role.sql), with Flyway as the owner"
                    + " (demo.require-restricted-db-user=true asked for this)");
        }
        List<String> keys = activeDemoKeys.get();
        if (!keys.isEmpty()) {
            p.add("API keys published in the repository are still active (" + String.join(", ", keys)
                    + "): revoke them (POST /api/admin/merchants/{id}/keys/{keyId}/revoke)");
        }
        return p;
    }

    private void password(List<String> p, String property) {
        String value = env.getProperty(property, "");
        if (value.contains("change-me")) {
            p.add(property + " is the demo password");
        } else if (STRONG_ENCODINGS.stream().noneMatch(value::startsWith)) {
            p.add(property + " is not a {bcrypt} (or {argon2}, {scrypt}, {pbkdf2}) hash");
        }
    }

    /** Seeded demo and test keys that still work (or work until a grace period ends): merchant and key prefix. */
    private static List<String> activeDemoKeys(JdbcClient jdbc) {
        return jdbc.sql("select merchant_id || ' ' || coalesce(key_prefix, '(no prefix)') from merchant_api_keys"
                        + " where (revoked_at is null or revoked_at > now()) and " + PUBLISHED + " order by 1")
                .param("hashes", publishedHashes()).query(String.class).list();
    }

    /** Whether the connected user could drop the audit table's triggers: it owns the table, or is a member of its owner. */
    public static boolean ownsAuditTable(JdbcClient jdbc) {
        return jdbc.sql("select coalesce(bool_or(pg_has_role(current_user, relowner, 'MEMBER')), false)"
                        + " from pg_class where relname = 'audit_events' and relkind = 'r' and relnamespace = 'public'::regnamespace")
                .query(Boolean.class).single();
    }

    private static final String PUBLISHED = """
            (key_hash in (:hashes) or key_prefix like 'demo-key-%' or key_prefix like 'test-key-%')""";

    /** Revokes the seeded demo and test keys that still work, each with an audit event; returns how many. */
    private static int revokePublishedKeys(JdbcClient jdbc, AuditTrail audit) {
        record Key(UUID id, String merchantId, String keyPrefix) { }
        List<Key> keys = jdbc.sql("select id, merchant_id, key_prefix from merchant_api_keys"
                        + " where (revoked_at is null or revoked_at > now()) and " + PUBLISHED + " for update")
                .param("hashes", publishedHashes()).query(Key.class).list();
        for (Key k : keys) {
            jdbc.sql("""
                            update merchant_api_keys set revoked_at = now(), revoked_by = :by, revoke_reason = :reason
                             where id = :id""")
                    .param("by", Actor.SYSTEM.name()).param("reason", "published in the repository")
                    .param("id", k.id()).update();
            audit.record(AuditEvent.of(Actor.SYSTEM, AuditAction.API_KEY_REVOKED).merchant(k.merchantId()).subject(k.id())
                    .detail("prefix", k.keyPrefix()).detail("reason", "published in the repository")
                    .detail("setting", "demo.revoke-published-keys"));
        }
        return keys.size();
    }

    private static List<String> publishedHashes() {
        return DEMO_API_KEYS.stream().map(ProductionReadiness::sha256).toList();
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
