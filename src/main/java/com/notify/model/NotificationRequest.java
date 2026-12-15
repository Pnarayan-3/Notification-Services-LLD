package com.notify.model;

import java.util.Map;
import java.util.Set;

/**
 * What a caller submits. {@code eventId} is the idempotency key supplied by the caller:
 * the same (eventId, user, channel) is never sent twice, even across restarts.
 */
public record NotificationRequest(String eventId, String userId, String templateId, Map<String, String> params,
                                  Set<Channel> channels, String locale, Priority priority) {
    public NotificationRequest {
        if (eventId == null || eventId.isBlank()) throw new IllegalArgumentException("eventId required");
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId required");
        if (templateId == null || templateId.isBlank()) throw new IllegalArgumentException("templateId required");
        if (channels == null || channels.isEmpty()) throw new IllegalArgumentException("at least one channel required");
        params = params == null ? Map.of() : Map.copyOf(params);
        channels = Set.copyOf(channels);
        locale = (locale == null || locale.isBlank()) ? "en" : locale;
        priority = priority == null ? Priority.NORMAL : priority;
    }

    public NotificationRequest(String eventId, String userId, String templateId, Map<String, String> params,
                               Set<Channel> channels, String locale) {
        this(eventId, userId, templateId, params, channels, locale, Priority.NORMAL);
    }

    public static NotificationRequest of(String eventId, String userId, String templateId,
                                         Map<String, String> params, Channel... channels) {
        return new NotificationRequest(eventId, userId, templateId, params, Set.of(channels), "en", Priority.NORMAL);
    }

    public NotificationRequest withPriority(Priority p) {
        return new NotificationRequest(eventId, userId, templateId, params, channels, locale, p);
    }
}
