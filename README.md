# Notification Service (LLD project)

Multi-channel (email, SMS, push) notification service in plain Java 17+. No dependencies; the webhook
server uses the JDK's built-in `com.sun.net.httpserver`.

## Run
    ./build.sh test     # 23 tests: concurrency, durability, webhooks over real HTTP
    ./build.sh demo     # end-to-end walkthrough, including a simulated restart

## Features
**Phase 1:** templates with locale fallback, idempotency, user preferences (opt-out, quiet hours), token-bucket
rate limiting, worker pool, provider failover, retries with backoff + jitter, dead-letter queue, status state
machine, observers, metrics.

**Phase 2:**
| Feature | Where |
|---|---|
| Durable storage + crash recovery | `FileNotificationRepository` (append-only journal), `NotificationService.recover()` |
| Deferred delivery for quiet hours | `PreferenceFilter`, `NotificationDispatcher.scheduleAt`, `UserPreferences.quietHoursEnd` |
| Recipient directory | `Contact`, `ContactRepository`, `Notification.recipient()` |
| Delivery receipts / webhooks | `NotificationService.handleDeliveryReceipt`, `WebhookServer` |
| Priority queue (HIGH/NORMAL/LOW) | `QueueItem`, `PriorityBlockingQueue` in the dispatcher |
| Diagrams | `docs/ARCHITECTURE.md` (class, sequence, state; Mermaid) |

## Request flow
    send(request)
      -> render template, resolve recipient from the contact directory
      -> per channel: saveIfAbsent(idempotency key)                 [dedupe, survives restarts]
      -> FilterChain: PreferenceFilter -> RateLimitFilter           [allow | defer | suppress]
      -> QUEUED -> priority queue -> workers -> providers in order  [failover]
      -> SENT | RETRYING (backoff + jitter) | DEAD_LETTER
      -> webhook receipt: SENT -> DELIVERED | BOUNCED

## Patterns
| Pattern | Where |
|---|---|
| Strategy / Adapter | `ChannelProvider`, `ProviderRegistry` |
| Chain of Responsibility | `FilterChain`, `NotificationFilter` |
| Observer | `StatusListener`, `StatusTracker` |
| Builder | `NotificationService.Builder` |
| Repository | `NotificationRepository`, `PreferenceRepository`, `TemplateRepository`, `ContactRepository` |
| State machine | `Status.canMoveTo`, `Notification.transitionTo` |
| Memento | `Notification.Snapshot` / `restore` (used by the journal) |

## Key design decisions
- **Idempotency key** is `eventId:userId:channel`, enforced atomically and persisted.
- **Persist before notify:** `StatusTracker` writes the new state to the repository before observers run, and a
  failed write propagates instead of being swallowed.
- **Defer, don't drop:** quiet hours hold a message until the window ends. HIGH priority (OTPs, security alerts)
  bypasses quiet hours but never an opt-out.
- **Retries don't consume rate-limit tokens;** limits apply once, at admission.
- **Receipts are idempotent:** duplicates return 200 so vendors stop retrying; impossible transitions return 409.
- **Delivery is at-least-once** (see `docs/ARCHITECTURE.md`).

## Known limitations
- The journal grows forever (no compaction), and reads are served from memory, so it suits thousands to low
  millions of records, not unbounded history. Swap in a JDBC repository behind `NotificationRepository` for more.
- Single JVM: the rate limiter, queue, and dedupe store would need Redis/DB/broker to scale out.
- LOW priority can starve under sustained HIGH load (no aging).
- Retry timers and deferrals are in-process; recovery rebuilds them from the journal on restart.
- Tests use a small built-in runner instead of JUnit (so they run offline); porting is mechanical.
