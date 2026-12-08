package com.notify.dispatch;

import com.notify.model.Notification;
import com.notify.model.Status;

/** Observer hook. Use it for logging, webhooks, or analytics on every state change. */
public interface StatusListener {
    void onStatusChange(Notification notification, Status from, Status to);
}
