package com.notify.repository;

import com.notify.model.Notification;
import com.notify.model.Status;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class InMemoryNotificationRepository implements NotificationRepository {
    private final Map<String, Notification> byKey = new ConcurrentHashMap<>();
    private final Map<String, Notification> byId = new ConcurrentHashMap<>();

    @Override public Notification saveIfAbsent(Notification n) {
        Notification existing = byKey.putIfAbsent(n.idempotencyKey(), n);
        if (existing != null) return existing;
        byId.put(n.id(), n);
        return n;
    }

    @Override public Optional<Notification> findById(String id) { return Optional.ofNullable(byId.get(id)); }

    @Override public Collection<Notification> findByStatus(Status status) {
        return byId.values().stream().filter(n -> n.status() == status).toList();
    }

    @Override public Collection<Notification> findAll() { return byId.values(); }
}
