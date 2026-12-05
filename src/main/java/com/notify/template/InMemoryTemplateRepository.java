package com.notify.template;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class InMemoryTemplateRepository implements TemplateRepository {
    private final Map<String, Template> store = new ConcurrentHashMap<>();

    @Override public void save(Template t) { store.put(t.id() + "|" + t.locale(), t); }

    @Override public Optional<Template> find(String id, String locale) {
        Template t = store.get(id + "|" + locale);
        return Optional.ofNullable(t != null ? t : store.get(id + "|en"));
    }
}
