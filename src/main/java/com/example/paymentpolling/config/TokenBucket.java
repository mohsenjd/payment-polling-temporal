package com.example.paymentpolling.config;

/**
 * Holds up to {@code capacity} tokens and gets them back at {@code tokensPerSecond}. Times are nanos from the
 * caller's clock, so tests can use a fake one.
 */
public final class TokenBucket {

    private final double capacity;
    private final double tokensPerNano;
    private double tokens;
    private long last;

    public TokenBucket(double tokensPerSecond, int capacity, long now) {
        this.capacity = Math.max(1, capacity);
        this.tokensPerNano = tokensPerSecond / 1e9;
        this.tokens = this.capacity;
        this.last = now;
    }

    /** Takes a token and returns 0, or returns how many nanos until one is available (taking nothing). */
    public synchronized long take(long now) {
        long wait = waitNanos(now);
        if (wait == 0) {
            tokens -= 1;
        }
        return wait;
    }

    /** 0 if a token is available now, otherwise nanos until there is one. Takes nothing. */
    synchronized long waitNanos(long now) {
        tokens = Math.min(capacity, tokens + (now - last) * tokensPerNano);
        last = now;
        return tokens >= 1 ? 0 : (long) Math.ceil((1 - tokens) / tokensPerNano);
    }

    /** A full bucket behaves exactly like a new one, so it can be forgotten. */
    synchronized boolean isFull(long now) {
        waitNanos(now);
        return tokens >= capacity;
    }
}
