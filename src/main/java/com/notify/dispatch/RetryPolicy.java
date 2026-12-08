package com.notify.dispatch;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Exponential backoff with jitter, so retries don't all hit a recovering provider at once. */
public record RetryPolicy(int maxAttempts, Duration baseDelay, double multiplier,
                          Duration maxDelay, double jitterRatio) {

    public static RetryPolicy defaults() {
        return new RetryPolicy(5, Duration.ofSeconds(1), 2.0, Duration.ofSeconds(30), 0.2);
    }

    public boolean shouldRetry(int attemptsSoFar) { return attemptsSoFar < maxAttempts; }

    public Duration delayFor(int attemptsSoFar) {
        double ms = baseDelay.toMillis() * Math.pow(multiplier, attemptsSoFar - 1);
        ms = Math.min(ms, maxDelay.toMillis());
        ms += ms * jitterRatio * ThreadLocalRandom.current().nextDouble();
        return Duration.ofMillis((long) ms);
    }
}
