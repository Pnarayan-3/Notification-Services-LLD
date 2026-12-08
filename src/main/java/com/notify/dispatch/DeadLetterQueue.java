package com.notify.dispatch;

import com.notify.model.Notification;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Notifications that exhausted retries or failed permanently. Kept for inspection and manual replay. */
public final class DeadLetterQueue {
    private final List<Notification> items = new CopyOnWriteArrayList<>();

    public void add(Notification n) { items.add(n); }
    public List<Notification> list() { return List.copyOf(items); }
    public int size() { return items.size(); }
}
