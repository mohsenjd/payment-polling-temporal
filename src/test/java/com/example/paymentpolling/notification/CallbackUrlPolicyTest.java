package com.example.paymentpolling.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.paymentpolling.merchant.MerchantNotification;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** IP literals only, so no test depends on DNS. */
class CallbackUrlPolicyTest {

    static final String DEFAULT = "http://localhost:8080/fake-merchant/webhook";
    final CallbackUrlPolicy policy = new CallbackUrlPolicy(false, DEFAULT);

    @ParameterizedTest
    @ValueSource(strings = {
            "http://localhost:8080/actuator",              // loopback by name
            "http://api.localhost/x",
            "http://127.0.0.1/x",
            "http://2130706433/x",                         // decimal form of 127.0.0.1
            "http://[::1]/x",
            "http://0.0.0.0/x",
            "http://169.254.169.254/latest/meta-data/",    // cloud metadata
            "http://10.1.2.3/x",
            "http://172.16.0.1/x",
            "http://192.168.1.10/x",
            "http://100.64.0.1/x",                         // carrier-grade NAT
            "http://[fd00::1]/x",                          // IPv6 unique local
            "http://[fe80::1]/x",                          // IPv6 link local
            "http://[::ffff:10.0.0.1]/x",                  // IPv4-mapped private
    })
    void blocksLocalPrivateAndInternalAddresses(String url) throws Exception {
        assertThat(policy.problem(url)).contains(CallbackUrlPolicy.PRIVATE_ADDRESS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://8.8.8.8/x", "file:///etc/passwd", "gopher://8.8.8.8/", "8.8.8.8/x", "not a url",
            "http://127.1/x", "http://0x7f.0.0.1/x"})  // java.net.URI finds no host in these: rejected as such
    void blocksOtherSchemesAndGarbage(String url) throws Exception {
        assertThat(policy.problem(url)).isPresent();
    }

    @Test
    void blocksCredentialsInUrl() throws Exception {
        assertThat(policy.problem("https://user:pw@8.8.8.8/x")).contains("must not contain credentials");
    }

    @Test
    void allowsPublicAddresses() throws Exception {
        assertThat(policy.problem("https://8.8.8.8/hooks/payments")).isEmpty();
        assertThat(policy.problem("http://8.8.8.8:8443/hooks")).isEmpty();
    }

    @Test
    void canRequireHttps() throws Exception {
        var strict = new CallbackUrlPolicy(true, DEFAULT);
        assertThat(strict.problem("http://8.8.8.8/x")).contains("must use https");
        assertThat(strict.problem("https://8.8.8.8/x")).isEmpty();
    }

    @Test
    void configuredDefaultIsTrusted() throws Exception {
        assertThat(policy.problem(DEFAULT)).isEmpty();
        assertThat(policy.problem("http://localhost:8080/fake-merchant/other")).isPresent();
    }

    /** URLs stored before validation existed (or that now resolve inward) are refused at send time, before any request. */
    @Test
    void senderRefusesUnsafeUrlBeforeSending() {
        var sender = new MerchantWebhookSender(RestClient.builder(), new ObjectMapper().findAndRegisterModules(), policy,
                new WebhookSecrets(new WebhookSecrets.Properties("secret", null)), null, null, "http://localhost/unused");
        var event = new MerchantNotification("e1", "payment.succeeded", UUID.randomUUID(), "m", BigDecimal.ONE, "EUR",
                "SUCCEEDED", null, Instant.now());

        assertThatThrownBy(() -> sender.send("http://169.254.169.254/latest/meta-data/", event))
                .isInstanceOf(CallbackUrlPolicy.UnsafeCallbackUrlException.class);
    }

    /** A payment without its own URL goes to its merchant's URL as it is now, checked like any other. */
    @Test
    void aPaymentWithoutItsOwnUrlUsesTheMerchantsCurrentUrl() {
        var store = org.mockito.Mockito.mock(MerchantWebhookStore.class);
        org.mockito.Mockito.when(store.url("m_moved")).thenReturn(java.util.Optional.of("http://10.1.2.3/hook"));
        var sender = new MerchantWebhookSender(RestClient.builder(), new ObjectMapper().findAndRegisterModules(), policy,
                new WebhookSecrets(new WebhookSecrets.Properties("secret", null)), store, null, "http://localhost/unused");
        var event = new MerchantNotification("e2", "refund.succeeded", UUID.randomUUID(), "m_moved", BigDecimal.ONE, "EUR",
                "SUCCEEDED", null, Instant.now());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> sender.send(null, event))
                .isInstanceOf(CallbackUrlPolicy.UnsafeCallbackUrlException.class); // it was the merchant's URL it checked
    }
}
