package com.example.paymentpolling.notification;

import com.example.paymentpolling.config.TokenBucket;
import com.example.paymentpolling.config.WebhookDeliveryProperties;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Webhooks a merchant has us send on request (test events and redeliveries) make this server POST to a URL the
 * merchant chose, so they get a small budget of their own, far below the API rate limit: otherwise they could be
 * used to flood someone else's server from ours. A token bucket per merchant, taken before anything is sent, so
 * parallel requests can't slip past it.
 */
@Component
public class WebhookSendLimiter {

    private final WebhookDeliveryProperties props;
    private final LongSupplier nanoTime;
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    @Autowired
    public WebhookSendLimiter(WebhookDeliveryProperties props) {
        this(props, System::nanoTime);
    }

    WebhookSendLimiter(WebhookDeliveryProperties props, LongSupplier nanoTime) {
        this.props = props;
        this.nanoTime = nanoTime;
    }

    /** @throws ResponseStatusException 429 with Retry-After when the merchant's budget is used up */
    public void acquire(String merchantId) {
        TokenBucket bucket = buckets.computeIfAbsent(merchantId, id ->
                new TokenBucket(props.onDemandSendsPerMinute() / 60.0, props.onDemandBurst(), nanoTime.getAsLong()));
        long wait = bucket.take(nanoTime.getAsLong());
        if (wait > 0) {
            long seconds = Math.max(1, (long) Math.ceil(Duration.ofNanos(wait).toMillis() / 1000.0));
            var headers = new HttpHeaders();
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "At most " + props.onDemandSendsPerMinute()
                    + " test webhooks and redeliveries a minute (bursts of " + props.onDemandBurst() + ")") {
                @Override
                public HttpHeaders getHeaders() {
                    return headers;
                }
            };
        }
    }
}
