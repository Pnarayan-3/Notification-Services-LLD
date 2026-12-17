package com.notify.repository;

import com.notify.model.Contact;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class InMemoryContactRepository implements ContactRepository {
    private final Map<String, Contact> store = new ConcurrentHashMap<>();

    @Override public void save(Contact c) { store.put(c.userId(), c); }
    @Override public Optional<Contact> find(String userId) { return Optional.ofNullable(store.get(userId)); }
}
