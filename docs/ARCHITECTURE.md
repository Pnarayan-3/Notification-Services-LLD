# Architecture

All diagrams are Mermaid; they render on GitHub and in most Markdown viewers.

## Class diagram

```mermaid
classDiagram
    class NotificationService {
        +send(NotificationRequest) List~Notification~
        +handleDeliveryReceipt(id, delivered, reason) ReceiptResult
        -admit(Notification)
        -recover() int
    }
    class FilterChain { +run(Notification) FilterResult }
    class NotificationFilter { <<interface>> +apply(Notification) FilterResult }
    class PreferenceFilter
    class RateLimitFilter
    class NotificationDispatcher {
        +enqueue(Notification)
        +scheduleAt(Notification, Instant)
        +awaitIdle(Duration) boolean
    }
    class StatusTracker { +move(Notification, Status) }
    class StatusListener { <<interface>> }
    class ChannelProvider { <<interface>> +send(Notification) }
    class ProviderRegistry { +providersFor(Channel) List }
    class NotificationRepository { <<interface>> +saveIfAbsent() +update() +findById() }
    class InMemoryNotificationRepository
    class FileNotificationRepository
    class ContactRepository { <<interface>> }
    class PreferenceRepository { <<interface>> }
    class TemplateRepository { <<interface>> }
    class RateLimiter { <<interface>> +tryAcquire(key) boolean }
    class TokenBucketRateLimiter
    class WebhookServer
    class Notification { status, attempts, priority, recipient, deliverAfter }

    NotificationService --> FilterChain
    NotificationService --> NotificationDispatcher
    NotificationService --> StatusTracker
    NotificationService --> NotificationRepository
    NotificationService --> ContactRepository
    NotificationService --> TemplateRepository
    FilterChain o-- NotificationFilter
    NotificationFilter <|.. PreferenceFilter
    NotificationFilter <|.. RateLimitFilter
    PreferenceFilter --> PreferenceRepository
    RateLimitFilter --> RateLimiter
    RateLimiter <|.. TokenBucketRateLimiter
    NotificationDispatcher --> ProviderRegistry
    NotificationDispatcher --> StatusTracker
    ProviderRegistry o-- ChannelProvider
    StatusTracker --> NotificationRepository
    StatusTracker o-- StatusListener
    NotificationRepository <|.. InMemoryNotificationRepository
    NotificationRepository <|.. FileNotificationRepository
    WebhookServer --> NotificationService
```

## Sequence: sending a notification

```mermaid
sequenceDiagram
    participant C as Caller
    participant S as NotificationService
    participant R as Repository
    participant F as FilterChain
    participant T as StatusTracker
    participant D as Dispatcher
    participant P as Providers
    C->>S: send(request)
    S->>S: render template, resolve recipient
    S->>R: saveIfAbsent(notification)
    alt duplicate key
        R-->>S: existing notification
        S-->>C: existing (no new send)
    else new
        S->>F: run(notification)
        alt allowed
            S->>T: move(QUEUED)
            T->>R: update (journal)
            S->>D: enqueue
            D->>P: send via primary
            opt primary fails
                D->>P: send via backup
            end
            alt success
                D->>T: move(SENT)
            else retryable and attempts left
                D->>T: move(RETRYING), then QUEUED after backoff
            else
                D->>T: move(DEAD_LETTER)
            end
        else quiet hours
            S->>T: move(DEFERRED)
            S->>D: scheduleAt(window end)
        else opted out / rate limited / no address
            S->>T: move(SUPPRESSED)
        end
        S-->>C: notification
    end
```

## Sequence: delivery receipt and crash recovery

```mermaid
sequenceDiagram
    participant V as Vendor
    participant W as WebhookServer
    participant S as NotificationService
    V->>W: POST /webhooks/delivery (secret, id, status)
    W->>S: handleDeliveryReceipt
    S-->>W: UPDATED | ALREADY_APPLIED | NOT_FOUND | INVALID_STATE
    W-->>V: 200 / 200 / 404 / 409
    Note over S: On startup, build() replays the journal and calls recover():<br/>PENDING -> admit, QUEUED -> enqueue,<br/>RETRYING -> QUEUED + enqueue, DEFERRED -> scheduleAt
```

## State machine

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> QUEUED
    PENDING --> DEFERRED: quiet hours
    PENDING --> SUPPRESSED: opt-out, no address, rate limit
    DEFERRED --> QUEUED: window ends
    QUEUED --> SENT
    QUEUED --> RETRYING: transient failure
    RETRYING --> QUEUED: after backoff
    QUEUED --> DEAD_LETTER: permanent failure or attempts exhausted
    SENT --> DELIVERED: receipt
    SENT --> BOUNCED: receipt
```

## Delivery guarantees

- **At-least-once.** State is journaled before the next step. If the process dies after a provider accepted a
  message but before `SENT` is written, recovery sends it again. Pass `notification.id()` to vendors that support
  idempotency keys to close that gap.
- **Exactly-once admission.** The idempotency key is persisted, so a re-submitted event is a no-op even after a restart.
