package com.example.paymentpolling;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** Boots the whole app against Temporal's in-memory test server (no external Temporal needed). */
@SpringBootTest(properties = "spring.temporal.test-server.enabled=true")
class PaymentPollingApplicationTest {

    @Test
    void contextLoads() {
    }
}
