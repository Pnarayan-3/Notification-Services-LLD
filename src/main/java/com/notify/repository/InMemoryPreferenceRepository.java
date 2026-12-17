package com.notify.repository;

import com.notify.model.UserPreferences;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class InMemoryPreferenceRepository implements PreferenceRepository {
    private final Map<String, UserPreferences> store = new ConcurrentHashMap<>();

    @Override public void save(UserPreferences p) { store.put(p.userId(), p); }

    @Override public UserPreferences find(String userId) {
        return store.getOrDefault(userId, UserPreferences.defaults(userId));
    }
}
