package com.example.paymentpolling;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Boots the whole app against Temporal's in-memory test server (no external Temporal needed). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.temporal.test-server.enabled=true")
class PaymentPollingApplicationTest {

    @Test
    void contextLoads() {
    }
}
