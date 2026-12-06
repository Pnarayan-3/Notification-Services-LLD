package com.notify.ratelimit;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One token bucket per key. Allows bursts up to capacity, refilling at a steady
 * rate.
 */
public final class TokenBucketRateLimiter implements RateLimiter {
    private final double capacity;
    private final double refillPerSecond;
    private final Clock clock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(int capacity, double refillPerSecond, Clock clock) {
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.clock = clock;
    }

    @Override
    public boolean tryAcquire(String key) {
        return buckets.computeIfAbsent(key, k -> new Bucket(capacity, clock.millis())).tryAcquire(clock.millis());
    }

    private final class Bucket {
        private double tokens;
        private long lastRefillMs;

        Bucket(double tokens, long nowMs) {
            this.tokens = tokens;
            this.lastRefillMs = nowMs;
        }

        synchronized boolean tryAcquire(long nowMs) {
            double elapsedSeconds = Math.max(0, nowMs - lastRefillMs) / 1000.0;
            tokens = Math.min(capacity, tokens + elapsedSeconds * refillPerSecond);
            lastRefillMs = nowMs;
            if (tokens >= 1) {
                tokens -= 1;
                return true;
            }
            return false;
        }
    }
}
