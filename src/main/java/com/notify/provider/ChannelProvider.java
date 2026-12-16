package com.notify.provider;

import com.notify.model.Channel;
import com.notify.model.Notification;

/** Adapter around a real vendor (SendGrid, Twilio, FCM...). Implementations must be thread-safe. */
public interface ChannelProvider {
    Channel channel();
    String name();
    void send(Notification notification) throws ProviderException;
}
