package com.notify.model;

import java.time.Instant;
import java.util.UUID;

/** A single notification to one user on one channel. Mutable state is guarded by this object's lock. */
public final class Notification {
    private final String id;
    private final String idempotencyKey;
    private final String userId;
    private final String recipient;   // resolved address: email, phone number, or device token
    private final Channel channel;
    private final Priority priority;
    private final String subject;
    private final String body;
    private final Instant createdAt;

    private Status status;
    private int attempts;
    private String lastError;
    private String providerUsed;
    private Instant deliverAfter;     // set while DEFERRED

    public Notification(String idempotencyKey, String userId, String recipient, Channel channel,
                        Priority priority, String subject, String body) {
        this(UUID.randomUUID().toString(), idempotencyKey, userId, recipient, channel, priority,
                subject, body, Instant.now(), Status.PENDING, 0, null, null, null);
    }

    /** Convenience for tests and simple callers: recipient defaults to the user id, priority to NORMAL. */
    public Notification(String idempotencyKey, String userId, Channel channel, String subject, String body) {
        this(idempotencyKey, userId, userId, channel, Priority.NORMAL, subject, body);
    }

    private Notification(String id, String key, String userId, String recipient, Channel channel, Priority priority,
                         String subject, String body, Instant createdAt, Status status, int attempts,
                         String lastError, String providerUsed, Instant deliverAfter) {
        this.id = id;
        this.idempotencyKey = key;
        this.userId = userId;
        this.recipient = recipient;
        this.channel = channel;
        this.priority = priority;
        this.subject = subject;
        this.body = body;
        this.createdAt = createdAt;
        this.status = status;
        this.attempts = attempts;
        this.lastError = lastError;
        this.providerUsed = providerUsed;
        this.deliverAfter = deliverAfter;
    }

    /** Immutable, consistent copy of all fields. Used by repositories to persist state. */
    public record Snapshot(String id, String idempotencyKey, String userId, String recipient, Channel channel,
                           Priority priority, String subject, String body, Instant createdAt, Status status,
                           int attempts, String lastError, String providerUsed, Instant deliverAfter) {}

    public synchronized Snapshot snapshot() {
        return new Snapshot(id, idempotencyKey, userId, recipient, channel, priority, subject, body, createdAt,
                status, attempts, lastError, providerUsed, deliverAfter);
    }

    public static Notification restore(Snapshot s) {
        return new Notification(s.id(), s.idempotencyKey(), s.userId(), s.recipient(), s.channel(), s.priority(),
                s.subject(), s.body(), s.createdAt(), s.status(), s.attempts(), s.lastError(),
                s.providerUsed(), s.deliverAfter());
    }

    /** Moves to the next state, enforcing the state machine. Returns the previous state. */
    public synchronized Status transitionTo(Status next) {
        if (!status.canMoveTo(next)) {
            throw new IllegalStateException("Illegal transition " + status + " -> " + next + " for " + id);
        }
        Status prev = status;
        status = next;
        return prev;
    }

    public String id() { return id; }
    public String idempotencyKey() { return idempotencyKey; }
    public String userId() { return userId; }
    public String recipient() { return recipient; }
    public Channel channel() { return channel; }
    public Priority priority() { return priority; }
    public String subject() { return subject; }
    public String body() { return body; }
    public Instant createdAt() { return createdAt; }

    public synchronized Status status() { return status; }
    public synchronized int attempts() { return attempts; }
    public synchronized int incrementAttempts() { return ++attempts; }
    public synchronized String lastError() { return lastError; }
    public synchronized void setLastError(String e) { this.lastError = e; }
    public synchronized String providerUsed() { return providerUsed; }
    public synchronized void setProviderUsed(String p) { this.providerUsed = p; }
    public synchronized Instant deliverAfter() { return deliverAfter; }
    public synchronized void setDeliverAfter(Instant t) { this.deliverAfter = t; }

    @Override public String toString() {
        return "Notification{" + userId + "/" + channel + " " + priority + " " + status() + " attempts=" + attempts()
                + (providerUsed() != null ? " via=" + providerUsed() : "")
                + (lastError() != null ? " err=" + lastError() : "") + "}";
    }
}
