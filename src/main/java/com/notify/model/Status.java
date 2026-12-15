package com.notify.model;

/**
 * Lifecycle of a single notification (one user, one channel).
 *
 * PENDING --> QUEUED --> SENT --> DELIVERED
 *    |  \        |  \       \--> BOUNCED   (provider receipts)
 *    |   \       |   \--> RETRYING --> QUEUED   (until success or attempts exhausted)
 *    |    \      \------> DEAD_LETTER
 *    |     \--> DEFERRED --> QUEUED          (quiet hours: released when the window ends)
 *    \--------> SUPPRESSED                   (opted out, no contact, rate limited)
 */
public enum Status {
    PENDING, DEFERRED, QUEUED, RETRYING, SENT, DELIVERED, BOUNCED, SUPPRESSED, DEAD_LETTER;

    public boolean canMoveTo(Status next) {
        return switch (this) {
            case PENDING -> next == QUEUED || next == SUPPRESSED || next == DEFERRED;
            case DEFERRED -> next == QUEUED;
            case QUEUED -> next == SENT || next == RETRYING || next == DEAD_LETTER;
            case RETRYING -> next == QUEUED;
            case SENT -> next == DELIVERED || next == BOUNCED;
            case DELIVERED, BOUNCED, SUPPRESSED, DEAD_LETTER -> false;
        };
    }
}
