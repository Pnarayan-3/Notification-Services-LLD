package com.notify.dispatch;

import com.notify.metrics.Metrics;
import com.notify.model.Notification;
import com.notify.model.Status;
import com.notify.repository.NotificationRepository;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Single place where state changes happen: enforces the state machine, persists the new state,
 * counts metrics, and notifies observers. Persistence happens before observers, and its failures
 * propagate (a state we couldn't record must not be silently treated as real).
 */
public final class StatusTracker {
    private final List<StatusListener> listeners = new CopyOnWriteArrayList<>();
    private final Metrics metrics;
    private final NotificationRepository repository;

    public StatusTracker(Metrics metrics, NotificationRepository repository) {
        this.metrics = metrics;
        this.repository = repository;
    }

    public void addListener(StatusListener l) { listeners.add(l); }

    public void move(Notification n, Status to) {
        Status from = n.transitionTo(to);
        repository.update(n);
        metrics.inc("notifications." + to);
        for (StatusListener l : listeners) {
            try {
                l.onStatusChange(n, from, to);
            } catch (RuntimeException ignored) {
                // A broken observer must never break delivery.
            }
        }
    }
}
