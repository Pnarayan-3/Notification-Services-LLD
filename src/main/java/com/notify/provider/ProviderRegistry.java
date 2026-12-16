package com.notify.provider;

import com.notify.model.Channel;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Ordered providers per channel. First is primary; the rest are failover backups. */
public final class ProviderRegistry {
    private final Map<Channel, List<ChannelProvider>> providers = new EnumMap<>(Channel.class);

    public synchronized ProviderRegistry register(ChannelProvider provider) {
        providers.computeIfAbsent(provider.channel(), c -> new CopyOnWriteArrayList<>()).add(provider);
        return this;
    }

    public synchronized List<ChannelProvider> providersFor(Channel channel) {
        return new ArrayList<>(providers.getOrDefault(channel, List.of()));
    }
}
