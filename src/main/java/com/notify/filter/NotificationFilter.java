package com.notify.filter;

import com.notify.model.Notification;

public interface NotificationFilter {
    FilterResult apply(Notification notification);
}
