package com.notify.template;

import java.util.Optional;

public interface TemplateRepository {
    void save(Template template);

    /** Finds by id and locale, falling back to English. */
    Optional<Template> find(String id, String locale);
}
