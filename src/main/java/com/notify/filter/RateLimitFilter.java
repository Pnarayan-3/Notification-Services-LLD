package com.notify.filter;

import com.notify.model.Notification;
import com.notify.ratelimit.RateLimiter;

public final class RateLimitFilter implements NotificationFilter {
    private final RateLimiter limiter;

    public RateLimitFilter(RateLimiter limiter) { this.limiter = limiter; }

    @Override public FilterResult apply(Notification n) {
        return limiter.tryAcquire(n.userId() + ":" + n.channel())
                ? FilterResult.allow()
                : FilterResult.block("rate limit exceeded");
    }
}
