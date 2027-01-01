package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The real production-mode start on a freshly migrated database: with every demo setting replaced and
 * {@code demo.revoke-published-keys=true}, the seeded keys are revoked (and audited) before the check, so the app starts,
 * and the published keys no longer work.
 */
@Import(TestcontainersConfiguration.class)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.temporal.test-server.enabled=true",
        "demo.production=true",
        "demo.revoke-published-keys=true",
        "demo.security.ops.password={bcrypt}$2a$12$abcdefghijklmnopqrstuuS0m3Fake.Hash.Value.For.Tests.Only",
        "demo.security.metrics.password={bcrypt}$2a$12$abcdefghijklmnopqrstuuS0m3Fake.Hash.Value.For.Tests.Only",
        "demo.merchant.webhook-secret=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx",
        "demo.merchant.webhook-secrets.m_northwind=nnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnn",
        "demo.merchant.secret-encryption-key=YW5vdGhlci0zMi1ieXRlLWtleS1mb3Itcm90YXRpb24=",
        "demo.merchant.require-https-callbacks=true",
        "demo.default-merchant-callback-url=https://hooks.example.com/payments",
        "demo.psp.base-url=https://api.provider.example",
        "demo.email.mode=smtp",
        "demo.settlement.daily-run=false",
        "spring.datasource.password=from-a-secret"})
class ProductionStartIntegrationTest {

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient jdbc;

    @Test
    void theTestsOwnerConnectionIsRecognisedAsOwner() {
        // The tests connect as the database's owner, who could drop audit_events' triggers.
        assertThat(com.example.paymentpolling.config.ProductionReadiness.ownsAuditTable(jdbc)).isTrue();
    }

    @Test
    void publishedKeysAreRevokedAndTheAppStarts() {
        int seeded = jdbc.sql("select count(*) from merchant_api_keys where key_prefix like 'demo-key-%' or key_prefix like 'test-key-%'")
                .query(Integer.class).single();
        assertThat(seeded).isGreaterThan(3);
        assertThat(jdbc.sql("select count(*) from merchant_api_keys where revoked_at is null or revoked_at > now()")
                .query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("""
                        select count(*) from audit_events
                         where action = 'API_KEY_REVOKED' and actor_type = 'SYSTEM' and details ->> 'reason' = 'published in the repository'""")
                .query(Integer.class).single()).isEqualTo(seeded);

        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(TestMerchants.as(http, "m_other").getForEntity("/api/payments", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
