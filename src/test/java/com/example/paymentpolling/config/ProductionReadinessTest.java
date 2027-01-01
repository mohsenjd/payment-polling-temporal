package com.example.paymentpolling.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

/** Production mode refuses every demo setting at once; outside it the same list is only a warning. */
class ProductionReadinessTest {

    private static final String BCRYPT = "{bcrypt}$2a$12$abcdefghijklmnopqrstuuS0m3Fake.Hash.Value.For.Tests.Only";
    private static final java.util.function.Supplier<List<String>> NO_KEYS = List::of;
    private static final String NEW_KEY = "YW5vdGhlci0zMi1ieXRlLWtleS1mb3Itcm90YXRpb24=";

    /** The shipped application.yml, as the app reads it. */
    private static MockEnvironment shipped() throws Exception {
        var env = new MockEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        return env;
    }

    /** A configuration with nothing left from the demo. */
    private static MockEnvironment ready() throws Exception {
        return (MockEnvironment) shipped()
                .withProperty("demo.production", "true")
                .withProperty("demo.security.ops.password", BCRYPT)
                .withProperty("demo.security.metrics.password", BCRYPT)
                .withProperty("demo.merchant.webhook-secret", "x".repeat(40))
                .withProperty("demo.merchant.webhook-secrets.m_northwind[0]", "n".repeat(40))
                .withProperty("demo.merchant.webhook-secrets.m_northwind[1]", "o".repeat(40))
                .withProperty("demo.merchant.secret-encryption-key", NEW_KEY)
                .withProperty("demo.merchant.require-https-callbacks", "true")
                .withProperty("demo.default-merchant-callback-url", "https://hooks.example.com/payments")
                .withProperty("demo.psp.base-url", "https://api.provider.example")
                .withProperty("demo.email.mode", "smtp")
                .withProperty("spring.datasource.password", "from-a-secret");
    }

    @Test
    void theShippedDemoSettingsAreAllNamed() throws Exception {
        List<String> problems = new ProductionReadiness(shipped(), () -> List.of("m_123 demo-key-m_123")).problems();
        assertThat(problems).hasSize(11);
        assertThat(String.join("\n", problems)).contains(
                "demo.security.ops.password is the demo password",
                "demo.security.metrics.password is the demo password",
                "demo.merchant.webhook-secret is the demo value",
                "demo.merchant.webhook-secrets.m_northwind has a secret shorter than 32",
                "still include the demo key",
                "require-https-callbacks is false",
                "default-merchant-callback-url",
                "demo.psp.base-url points at the built-in fake provider",
                "demo.email.mode is not smtp",
                "spring.datasource.password is the demo's",
                "API keys published in the repository are still active (m_123 demo-key-m_123)");
    }

    @Test
    void aCleanConfigurationStarts() throws Exception {
        var check = new ProductionReadiness(ready(), NO_KEYS);
        assertThat(check.problems()).isEmpty();
        assertThatCode(check::afterPropertiesSet).doesNotThrowAnyException();
    }

    @Test
    void anOwnerDatabaseUserIsRefusedOnlyWhenAskedFor() throws Exception {
        var owner = (java.util.function.BooleanSupplier) () -> true;
        assertThat(new ProductionReadiness(ready(), NO_KEYS, () -> 0, owner).problems()).isEmpty(); // default: allowed
        assertThat(new ProductionReadiness(ready().withProperty("demo.require-restricted-db-user", "true"), NO_KEYS, () -> 0, owner)
                .problems()).singleElement().asString().contains("owns audit_events");
        assertThat(new ProductionReadiness(ready().withProperty("demo.require-restricted-db-user", "true"), NO_KEYS, () -> 0,
                () -> false).problems()).isEmpty(); // a restricted user passes
    }

    @Test
    void eachRuleOnItsOwn() throws Exception {
        assertThat(new ProductionReadiness(ready().withProperty("demo.security.ops.password", "{noop}long-but-plain"), NO_KEYS)
                .problems()).singleElement().asString().contains("not a {bcrypt}");
        assertThat(new ProductionReadiness(ready().withProperty("demo.default-merchant-callback-url", "http://hooks.example.com"), NO_KEYS)
                .problems()).singleElement().asString().contains("not https");
        assertThat(new ProductionReadiness(ready().withProperty("demo.rate-limit.enabled", "false"), NO_KEYS)
                .problems()).singleElement().asString().contains("rate-limit.enabled is false");
        assertThat(new ProductionReadiness(ready().withProperty("demo.auth-failure-limit.enabled", "false"), NO_KEYS)
                .problems()).singleElement().asString().contains("auth-failure-limit.enabled is false");
        assertThat(new ProductionReadiness(ready().withProperty("demo.auth-failure-limit.trusted-proxies[0]", "0.0.0.0/0"), NO_KEYS)
                .problems()).singleElement().asString().contains("any client could choose its own address");
        assertThat(new ProductionReadiness(ready().withProperty("demo.merchant.secret-encryption-keys.old",
                ProductionReadiness.DEMO_ENCRYPTION_KEY).withProperty("demo.merchant.secret-encryption-key-id", "default"), NO_KEYS)
                .problems()).singleElement().asString().contains("demo key");
        assertThat(new ProductionReadiness(ready().withProperty("demo.merchant.secret-encryption-key", "change-me"), NO_KEYS)
                .problems()).singleElement().asString().contains("secret-encryption-key is a placeholder");
        assertThat(new ProductionReadiness(ready().withProperty("spring.datasource.password", "change-me"), NO_KEYS)
                .problems()).singleElement().asString().contains("spring.datasource.password is the demo's (a placeholder)");
        assertThat(new ProductionReadiness(ready(), () -> List.of("m_x test-key-m_x")).problems())
                .singleElement().asString().contains("m_x test-key-m_x");
    }

    @Test
    void productionModeRefusesToStartListingEverything_demoModeOnlyWarns() throws Exception {
        assertThatThrownBy(() -> new ProductionReadiness(shipped().withProperty("demo.production", "true"), NO_KEYS).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Production mode is on, but 10 setting(s) are still the demo's, so the app will not start:")
                .hasMessageContaining("demo.email.mode is not smtp");
        var prodProfile = shipped();
        prodProfile.setActiveProfiles("prod");
        assertThat(ProductionReadiness.isProduction(prodProfile)).isTrue();
        assertThatCode(() -> new ProductionReadiness(shipped(), NO_KEYS).afterPropertiesSet()).doesNotThrowAnyException();
    }

    @Test
    void publishedKeysAreRevokedOnlyWhenAskedAndBeforeTheCheck() throws Exception {
        var keys = new java.util.ArrayList<>(List.of("m_123 demo-key-m_123"));
        var revokes = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.IntSupplier revoke = () -> { revokes.incrementAndGet(); int n = keys.size(); keys.clear(); return n; };

        assertThatThrownBy(() -> new ProductionReadiness(ready(), () -> List.copyOf(keys), revoke).afterPropertiesSet())
                .hasMessageContaining("m_123 demo-key-m_123");
        assertThat(revokes).hasValue(0);

        assertThatCode(() -> new ProductionReadiness(ready().withProperty("demo.revoke-published-keys", "true"),
                () -> List.copyOf(keys), revoke).afterPropertiesSet()).doesNotThrowAnyException();
        assertThat(revokes).hasValue(1);
    }
}
