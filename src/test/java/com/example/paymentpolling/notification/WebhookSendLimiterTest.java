package com.example.paymentpolling.notification;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.paymentpolling.config.WebhookDeliveryProperties;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class WebhookSendLimiterTest {

    @Test
    void aBurstThenOneEveryTenSecondsPerMerchant() {
        AtomicLong now = new AtomicLong();
        var limiter = new WebhookSendLimiter(new WebhookDeliveryProperties(Duration.ofDays(30), Duration.ofHours(1), 6, 3), now::get);
        for (int i = 0; i < 3; i++) {
            limiter.acquire("m_1");
        }
        assertThatThrownBy(() -> limiter.acquire("m_1")).isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> {
                    var r = (ResponseStatusException) e;
                    org.assertj.core.api.Assertions.assertThat(r.getStatusCode().value()).isEqualTo(429);
                    org.assertj.core.api.Assertions.assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("10");
                });
        assertThatCode(() -> limiter.acquire("m_2")).doesNotThrowAnyException(); // per merchant
        now.addAndGet(Duration.ofSeconds(10).toNanos());
        assertThatCode(() -> limiter.acquire("m_1")).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.acquire("m_1")).isInstanceOf(ResponseStatusException.class);
    }
}
