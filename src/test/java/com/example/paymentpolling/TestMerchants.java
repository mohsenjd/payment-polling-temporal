package com.example.paymentpolling;

import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.client.RestTemplateBuilder;

/** HTTP clients that call the payment API as a test merchant (seeded by db/migration/V1000__test_merchants.sql). */
public final class TestMerchants {

    private TestMerchants() {
    }

    public static TestRestTemplate as(TestRestTemplate http, String merchantId) {
        return new TestRestTemplate(new RestTemplateBuilder()
                .rootUri(http.getRootUri())
                .defaultHeader("Authorization", "Bearer test-key-" + merchantId));
    }
}
