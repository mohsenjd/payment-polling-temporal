package com.example.paymentpolling;

import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.client.RestTemplateBuilder;

/** HTTP clients that call the payment API as a test merchant (seeded by db/migration/V1000__test_merchants.sql). */
public final class TestMerchants {

    private TestMerchants() {
    }

    /**
     * A builder on the JDK HTTP client, as the app's own test client uses (spring.http.client.factory). Left to
     * detect, a builder picks Apache HttpClient (on the classpath for webhooks), which retries 429s by itself and
     * would hide the rate limits these tests check.
     */
    public static RestTemplateBuilder builder() {
        return new RestTemplateBuilder().requestFactoryBuilder(org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder.jdk());
    }

    public static TestRestTemplate as(TestRestTemplate http, String merchantId) {
        return new TestRestTemplate(builder()
                .rootUri(http.getRootUri())
                .defaultHeader("Authorization", "Bearer test-key-" + merchantId));
    }
}
