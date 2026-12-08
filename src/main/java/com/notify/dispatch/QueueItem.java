package com.notify.dispatch;

import com.notify.model.Notification;

/** Orders by priority, then by arrival, so equal priorities stay FIFO. */
record QueueItem(Notification notification, long sequence) implements Comparable<QueueItem> {
    @Override public int compareTo(QueueItem o) {
        int byPriority = notification.priority().compareTo(o.notification.priority());
        return byPriority != 0 ? byPriority : Long.compare(sequence, o.sequence);
    }
}
