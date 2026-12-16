package com.notify.filter;

import java.time.Instant;

/** Outcome of a filter: allow, block for good (suppress), or hold until a later time (defer). */
public record FilterResult(boolean allowed, String reason, Instant deferUntil) {
    private static final FilterResult ALLOW = new FilterResult(true, null, null);

    public static FilterResult allow() { return ALLOW; }
    public static FilterResult block(String reason) { return new FilterResult(false, reason, null); }
    public static FilterResult defer(String reason, Instant until) { return new FilterResult(false, reason, until); }

    public boolean isDeferred() { return deferUntil != null; }
}
