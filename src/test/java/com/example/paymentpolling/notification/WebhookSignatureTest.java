package com.example.paymentpolling.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class WebhookSignatureTest {

    private static final String BODY = "{\"eventId\":\"p1:SUCCEEDED\",\"amount\":25.00}";
    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    private static final Duration TOLERANCE = WebhookSignature.DEFAULT_TOLERANCE;

    @Test
    void validSignatureVerifies() {
        String header = WebhookSignature.sign(BODY, NOW, List.of("s3cret"));

        assertThat(header).matches("t=" + NOW.getEpochSecond() + ",v1=[0-9a-f]{64}");
        assertThat(WebhookSignature.verify(header, BODY, "s3cret", NOW.plusSeconds(30), TOLERANCE)).isEmpty();
    }

    @Test
    void tamperedBodyOrWrongSecretFails() {
        String header = WebhookSignature.sign(BODY, NOW, List.of("s3cret"));

        assertThat(WebhookSignature.verify(header, BODY.replace("25.00", "2500.00"), "s3cret", NOW, TOLERANCE))
                .contains("signature does not match");
        assertThat(WebhookSignature.verify(header, BODY, "other", NOW, TOLERANCE)).contains("signature does not match");
    }

    @Test
    void timestampIsPartOfTheSignature() {
        String header = WebhookSignature.sign(BODY, NOW, List.of("s3cret"));
        String moved = header.replace("t=" + NOW.getEpochSecond(), "t=" + NOW.plusSeconds(600).getEpochSecond());

        // A replayer can't refresh the timestamp: the signature covers it.
        assertThat(WebhookSignature.verify(moved, BODY, "s3cret", NOW.plusSeconds(600), TOLERANCE))
                .contains("signature does not match");
    }

    @Test
    void oldOrFutureTimestampsAreRejected() {
        String header = WebhookSignature.sign(BODY, NOW, List.of("s3cret"));

        assertThat(WebhookSignature.verify(header, BODY, "s3cret", NOW.plus(Duration.ofMinutes(6)), TOLERANCE))
                .contains("timestamp too old (replayed?)");
        assertThat(WebhookSignature.verify(header, BODY, "s3cret", NOW.minus(Duration.ofMinutes(6)), TOLERANCE))
                .contains("timestamp in the future");
        assertThat(WebhookSignature.verify(header, BODY, "s3cret", NOW.plus(Duration.ofMinutes(5)), TOLERANCE)).isEmpty();
    }

    @Test
    void duringRotationEitherSecretVerifies() {
        String header = WebhookSignature.sign(BODY, NOW, List.of("new", "old"));

        assertThat(header.split(",v1=")).hasSize(3);
        assertThat(WebhookSignature.verify(header, BODY, "new", NOW, TOLERANCE)).isEmpty();
        assertThat(WebhookSignature.verify(header, BODY, "old", NOW, TOLERANCE)).isEmpty();
        assertThat(WebhookSignature.verify(header, BODY, "retired", NOW, TOLERANCE)).isPresent();
    }

    @Test
    void malformedHeadersAreRejectedNotThrown() {
        assertThat(WebhookSignature.verify(null, BODY, "s", NOW, TOLERANCE)).contains("missing signature");
        assertThat(WebhookSignature.verify("sha256=abc", BODY, "s", NOW, TOLERANCE)).contains("malformed signature");
        assertThat(WebhookSignature.verify("t=x,v1=abc", BODY, "s", NOW, TOLERANCE)).contains("malformed timestamp");
        assertThat(WebhookSignature.verify("garbage", BODY, "s", NOW, TOLERANCE)).contains("malformed signature");
        assertThatThrownBy(() -> WebhookSignature.sign(BODY, NOW, List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
