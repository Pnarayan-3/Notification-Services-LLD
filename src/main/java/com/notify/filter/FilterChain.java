package com.notify.filter;

import com.notify.model.Notification;
import java.util.List;

/** Chain of Responsibility: filters run in order, and the first one to block wins. */
public final class FilterChain {
    private final List<NotificationFilter> filters;

    public FilterChain(List<NotificationFilter> filters) { this.filters = List.copyOf(filters); }

    public FilterResult run(Notification n) {
        for (NotificationFilter f : filters) {
            FilterResult r = f.apply(n);
            if (!r.allowed()) return r;
        }
        return FilterResult.allow();
    }
}
