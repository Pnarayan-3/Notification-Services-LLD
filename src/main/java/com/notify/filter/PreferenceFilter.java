package com.notify.filter;

import com.notify.model.Notification;
import com.notify.model.Priority;
import com.notify.model.UserPreferences;
import com.notify.repository.PreferenceRepository;
import java.time.Clock;
import java.time.Instant;

/**
 * Opt-outs are always honored. Quiet hours defer (not drop) the message until the window ends,
 * except HIGH priority messages (OTPs, security alerts), which bypass quiet hours.
 */
public final class PreferenceFilter implements NotificationFilter {
    private final PreferenceRepository prefs;
    private final Clock clock;

    public PreferenceFilter(PreferenceRepository prefs, Clock clock) {
        this.prefs = prefs;
        this.clock = clock;
    }

    @Override public FilterResult apply(Notification n) {
        UserPreferences p = prefs.find(n.userId());
        if (!p.allows(n.channel())) return FilterResult.block("user opted out of " + n.channel());
        if (n.priority() != Priority.HIGH) {
            Instant end = p.quietHoursEnd(clock.instant());
            if (end != null) return FilterResult.defer("quiet hours until " + end, end);
        }
        return FilterResult.allow();
    }
}
