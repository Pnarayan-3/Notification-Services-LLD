package com.notify.ratelimit;

public interface RateLimiter {
    /** Consumes one permit for the key. Returns false if the caller is over its limit. */
    boolean tryAcquire(String key);
}
