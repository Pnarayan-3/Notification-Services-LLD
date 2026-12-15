package com.notify.model;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Set;

public record UserPreferences(String userId, Set<Channel> optedOut,
                              LocalTime quietStart, LocalTime quietEnd, ZoneId zone) {

    public static UserPreferences defaults(String userId) {
        return new UserPreferences(userId, Set.of(), null, null, ZoneId.systemDefault());
    }

    public boolean allows(Channel channel) {
        return !optedOut.contains(channel);
    }

    /** Handles windows that wrap past midnight, e.g. 22:00 to 07:00. */
    public boolean inQuietHours(Instant now) {
        if (quietStart == null || quietEnd == null || quietStart.equals(quietEnd)) return false;
        LocalTime t = now.atZone(zone).toLocalTime();
        return quietStart.isBefore(quietEnd)
                ? !t.isBefore(quietStart) && t.isBefore(quietEnd)
                : !t.isBefore(quietStart) || t.isBefore(quietEnd);
    }

    /** The next moment the quiet window ends, or null if {@code now} is not inside it. */
    public Instant quietHoursEnd(Instant now) {
        if (!inQuietHours(now)) return null;
        ZonedDateTime t = now.atZone(zone);
        ZonedDateTime end = t.with(quietEnd);
        if (!end.isAfter(t)) end = end.plusDays(1);   // late-evening part of a window that wraps midnight
        return end.toInstant();
    }
}
