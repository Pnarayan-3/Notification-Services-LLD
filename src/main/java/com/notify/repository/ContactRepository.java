package com.notify.repository;

import com.notify.model.Contact;
import java.util.Optional;

public interface ContactRepository {
    void save(Contact contact);
    Optional<Contact> find(String userId);
}
