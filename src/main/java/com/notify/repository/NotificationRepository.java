package com.notify.repository;

import com.notify.model.Notification;
import com.notify.model.Status;
import java.util.Collection;
import java.util.Optional;

public interface NotificationRepository {
    /**
     * Atomically stores the notification unless one with the same idempotency key exists.
     * Returns the stored instance: {@code n} if it was new, otherwise the existing one.
     */
    Notification saveIfAbsent(Notification n);

    /** Persists the notification's current state. Called after every status change. */
    default void update(Notification n) { }

    Optional<Notification> findById(String id);

    Collection<Notification> findByStatus(Status status);

    Collection<Notification> findAll();
}
