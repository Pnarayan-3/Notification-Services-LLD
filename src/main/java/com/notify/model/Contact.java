package com.notify.model;

/** Where to reach a user on each channel. Any field may be null if the user has no such contact. */
public record Contact(String userId, String email, String phone, String deviceToken) {
    public String addressFor(Channel channel) {
        String v = switch (channel) {
            case EMAIL -> email;
            case SMS -> phone;
            case PUSH -> deviceToken;
        };
        return (v == null || v.isBlank()) ? null : v;
    }
}
