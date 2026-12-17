package com.notify.repository;

import com.notify.model.UserPreferences;

public interface PreferenceRepository {
    void save(UserPreferences prefs);

    /** Never null: users with no saved preferences get the defaults. */
    UserPreferences find(String userId);
}
