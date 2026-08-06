# Message vs Event vs Notification

> Three words used interchangeably in most codebases, and the specific bugs that result from conflating them.

**Depends on:** [Event Models](../04-event-models/README.md), [Channel Models](../05-channel-models/README.md), [Delivery Guarantees](../06-delivery-guarantees/README.md)
**Used by:** [Domain Boundaries](../08-domain-boundaries/README.md), [Notification](../../part-2-domain-model/08-notification/README.md), [Template](../../part-2-domain-model/09-template/README.md), [Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md)

## Core Idea

- An **Event** is a fact: *the order was paid*. It happened once, is immutable, and is true independently of who reads it.
- A **Message** is the envelope that carries that fact across a Channel. It is infrastructure, has a lifetime bounded by Delivery, and there may be many Messages for one Event.
- A **Notification** is a user-facing artifact *derived from* one or more Events, rendered through a Template for a specific Channel and Recipient. It is content, not fact, and its cardinality relative to Events is arbitrary.

The cardinality is the whole point: **one Event → N Messages → M Notifications**, where N, M, and 1 are all independent. Systems that model these as a single entity — a table called `notifications` with a `retry_count` column and a `payload` column and a `body` column — are asserting 1:1:1, and every requirement that violates that assertion (digests, retries, multi-channel, localization) becomes a hack.

## Concept

### Three entities, three lifetimes, three owners

| | Event | Message | Notification |
|---|---|---|---|
| Nature | A fact that happened | An envelope in transit | Rendered content for a human |
| Mutability | Immutable forever | Immutable, but re-created per attempt | Immutable once rendered; re-rendered on template change |
| Lifetime | Retained for audit/replay (months) | Until acknowledged or dead-lettered (minutes–days) | Until read/expired (days–forever for in-app) |
| Addressing | Unaddressed | Addressed to a Subscription/Channel | Addressed to a Recipient |
| Owner | Producing domain | Messaging infrastructure | Notification domain |
| Cardinality | 1 | N per Event per Subscription attempt | M per Event, 0 ≤ M |
| Truth | True regardless of delivery | Neither true nor false | May be stale or superseded |

The lifetime column explains why they cannot share a table. An Event is retained for months because replay and audit need it. A Message is deleted after acknowledgment because retaining every attempt of every hop is unaffordable. An in-app Notification is retained until the user reads it, which might be never. One retention policy cannot serve three requirements.

### The cardinality chain

```mermaid
flowchart TD
    E["Event: order.shipped.v1<br/>occurred once, immutable"] --> M1["Message → notifier Subscription"]
    E --> M2["Message → analytics Subscription"]
    E --> M3["Message → partner webhook Subscription"]
    M1 --> AR["Audience resolution:<br/>buyer + gift recipient"]
    AR --> N1["Notification: email to buyer<br/>(en-US template)"]
    AR --> N2["Notification: push to buyer<br/>(short template)"]
    AR --> N3["Notification: SMS to gift recipient<br/>(ja-JP template)"]
    N1 --> D1[Delivery over Email Channel]
    N2 --> D2[Delivery over Push Channel]
    N3 --> D3[Delivery over SMS Channel]
    D2 -.->|failed, retry| D2b[Second Delivery Attempt<br/>new Message, same Notification]
```

One Event. Three Messages at the Subscription layer. Three Notifications. Four Delivery Attempts, each carrying its own Message. If any of these were the same entity, this diagram could not be represented.

The reverse direction matters equally: **M can be less than 1**. A digest Notification aggregates fifty `comment.created` Events into one email. A suppressed Notification derives from an Event but is never rendered. An Event with no interested Recipients produces zero Notifications, and that is a success, not a failure.

### The bug catalogue

Each conflation produces a characteristic, recognizable defect.

**Conflating Event with Notification: the un-replayable system.**
The producing service creates rows in a `notifications` table directly. There is no Event record. Consequences: a new Subscriber added next month cannot see last month's facts; a template bug cannot be fixed by re-rendering because the fact was never stored separately from the rendered text; and analytics must parse email bodies to recover business data. The system has no memory of *what happened*, only of *what it said*.

**Conflating Event with Message: retry counters on immutable facts.**
The Event row gains `retry_count`, `last_error`, and `status`. Now the Event is mutable, which breaks replay (state has advanced), breaks fan-out (whose retry count is it? the analytics Subscriber's or the webhook Subscriber's?), and creates write contention on a table that should be append-only. The symptom is the classic "we retried the Event and it re-delivered to everyone, including the five Subscribers that had already succeeded."

**Conflating Message with Notification: duplicate content on retry.**
Because the Notification *is* the Message, each retry re-renders. If the Template changed between attempts, or if the content interpolates `now()`, or if the underlying entity's state moved on, the Recipient receives a different message than the one that failed. In the worst version the retry re-renders against current state and sends "your order was delivered" as retry of "your order shipped."

**Assuming a Notification is idempotent because the Event was.**
The most subtle and most expensive. The Event `payment.captured` is idempotent to process — `SET status='PAID'` twice is harmless. Engineers reason "the Event is idempotent, so at-least-once is fine," and omit Deduplication on the notification path. But the Notification derived from it is *not* idempotent: sending "You have been charged $420" twice is not the same as sending it once. The Recipient calls support believing they were double-charged.

```mermaid
flowchart LR
    subgraph "Idempotent (safe to repeat)"
    E1[Event: payment.captured] --> P1["UPDATE orders SET status='PAID'<br/>same result every time"]
    end
    subgraph "NOT idempotent (repeat is a defect)"
    E2[Event: payment.captured] --> N["Notification: 'You were charged $420'"]
    N --> S1[SMS attempt 1 — sent]
    N --> S2[SMS attempt 2 — user believes double charge]
    end
```

Idempotency is a property of the **effect**, not of the Event. The same Event feeding two Subscribers can be idempotent for one and non-idempotent for the other. This is why Deduplication keys must be scoped per (Event, Recipient, Channel) on the notification path — the granularity where the non-idempotent effect actually occurs.

### Why "notify" is the wrong verb in a domain service

A revealing test: does the producing domain service contain the word "email," "SMS," "push," or "template" anywhere? If so, the Event/Notification boundary has been crossed in the wrong direction.

```java
// Wrong: the order domain now owns channel choice, template ids, and copy.
orderService.markShipped(order);
emailService.send(order.buyerEmail(), "shipped-template", Map.of("tracking", id));
smsService.send(order.buyerPhone(), "Your order shipped: " + id);
```

The order service now has a reason to be redeployed when marketing rewrites the email, when a new locale is added, and when SMS is replaced with WhatsApp. It also cannot express "respect quiet hours" or "the user disabled SMS," because Preferences are not its concern and it has no access to them.

```java
// Right: the order domain asserts a fact and stops.
orderService.markShipped(order);              // publishes order.shipped.v1
```

Everything about channels, templates, locales, quiet hours, and rate caps lives behind the Subscription in the notification domain — the boundary formalized in [Domain Boundaries](../08-domain-boundaries/README.md).

### Where each Delivery Guarantee actually applies

The guarantees from [Delivery Guarantees](../06-delivery-guarantees/README.md) attach to different layers, and this is where the vocabulary distinction earns its keep:

| Layer | Guarantee applies to | Practical statement |
|---|---|---|
| Event | Durability and Ordering | "The fact is recorded exactly once and retained for 30 days" |
| Message | Delivery multiplicity | "Each Subscription receives the Message at least once" |
| Notification | Effect multiplicity | "The Recipient sees the content at most once per (Event, Channel)" |

The Event is stored exactly once. The Message is delivered at-least-once. The Notification must have an at-most-once *effect*. These three statements are simultaneously true and describe three different things. A system that only has one word for all three cannot even express its own correctness requirements.

## Model / Design

```mermaid
erDiagram
    EVENT ||--o{ MESSAGE : "carried by"
    EVENT ||--o{ NOTIFICATION : "derives"
    NOTIFICATION }o--|| RECIPIENT : "addressed to"
    NOTIFICATION }o--|| TEMPLATE : "rendered with"
    NOTIFICATION ||--o{ DELIVERY_ATTEMPT : "attempted via"
    DELIVERY_ATTEMPT }o--|| CHANNEL : "over"
    SUBSCRIPTION ||--o{ MESSAGE : "routes"

    EVENT {
        uuid id PK
        string type
        timestamptz occurred_at
        jsonb payload
    }
    MESSAGE {
        uuid id PK
        uuid event_id FK
        uuid subscription_id FK
        int attempt_number
    }
    NOTIFICATION {
        uuid id PK
        uuid recipient_id FK
        uuid template_id FK
        string channel
        text rendered_body
        string dedup_key
        timestamptz rendered_at
    }
    DELIVERY_ATTEMPT {
        uuid id PK
        uuid notification_id FK
        int attempt_number
        string status
    }
```

Two structural details carry most of the value. `Notification.rendered_body` is populated **once**, at render time, and retries reuse it — that is what prevents content drift across attempts. And `Notification.dedup_key` is derived from `(event_id, recipient_id, channel)`, which is the exact granularity at which a duplicate is user-visible.

The digest case shows why the Event→Notification relationship needs its own join table when aggregation exists:

```mermaid
erDiagram
    EVENT }o--o{ NOTIFICATION : notification_events
    notification_events {
        uuid notification_id FK
        uuid event_id FK
    }
```

Fifty `comment.created` Events, one digest Notification, fifty join rows. Without this table, "which comments were in yesterday's digest?" is unanswerable, and a re-send would either duplicate or omit.

## Code

The three types, deliberately unrelated in the type system so no code path can substitute one for another:

```java
package com.handbook.events.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A fact. Immutable. Unaddressed. Owned by the producing domain. */
public record EventRecord(
    UUID id, String type, String subject,
    Instant occurredAt, Object payload
) {}

/** An envelope in transit. One per Subscription per attempt. Infrastructure-owned. */
public record Message(
    UUID id, UUID eventId, UUID subscriptionId,
    int attemptNumber, byte[] serializedEnvelope
) {}

/** Rendered content for a Recipient on a Channel. Derived from >= 1 Events. */
public record Notification(
    UUID id,
    List<UUID> sourceEventIds,      // >= 1: digests aggregate many
    UUID recipientId,
    ChannelType channel,
    UUID templateId,
    String renderedSubject,
    String renderedBody,
    String dedupKey,
    Instant renderedAt
) {}
```

The Deduplication key derivation, which is where the non-idempotent effect is guarded. Note it is a function of the *logical* identity, not of the attempt:

```java
package com.handbook.events.notify;

public final class NotificationDedupKey {

    /** Stable across all retries and all upstream hops for the same logical Notification. */
    public static String of(UUID eventId, UUID recipientId, ChannelType channel) {
        return "%s:%s:%s".formatted(eventId, recipientId, channel);
    }

    /** Digests key on the window, not the Events, since the Event set is by definition open. */
    public static String ofDigest(UUID recipientId, ChannelType channel, LocalDate window) {
        return "digest:%s:%s:%s".formatted(recipientId, channel, window);
    }

    private NotificationDedupKey() {}
}
```

Render once, deliver many — the invariant that keeps content stable across retries:

```java
@Transactional
public Notification materialize(EventRecord event, Recipient recipient, ChannelType channel) {
    String key = NotificationDedupKey.of(event.id(), recipient.id(), channel);
    return notifications.findByDedupKey(key)
        .orElseGet(() -> notifications.save(renderer.render(event, recipient, channel)));
}
```

A retry calls `materialize` and gets the *existing* Notification with its original `renderedBody`. Only the `DeliveryAttempt` is new. This single method eliminates the entire class of content-drift bugs.

## Database

Three tables with three retention policies, which is the concrete reason for the separation:

```sql
-- Facts: append-only, long retention, partitioned by time.
-- (DDL in Chapter 4 — Event Models.)

-- Envelopes in transit: short retention, high churn.
CREATE TABLE messages (
    id              UUID PRIMARY KEY,
    event_id        UUID NOT NULL,
    subscription_id UUID NOT NULL REFERENCES subscriptions (id),
    attempt_number  INT  NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (event_id, subscription_id, attempt_number)
);

-- Rendered content: retained per product policy, read by the in-app inbox.
CREATE TABLE notifications (
    id                UUID PRIMARY KEY,
    recipient_id      UUID NOT NULL REFERENCES recipients (id),
    channel           channel_type NOT NULL,
    template_id       UUID NOT NULL REFERENCES templates (id),
    rendered_subject  TEXT,
    rendered_body     TEXT NOT NULL,
    dedup_key         TEXT NOT NULL,
    rendered_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    read_at           TIMESTAMPTZ,
    expires_at        TIMESTAMPTZ
);

-- The guard against a user-visible duplicate. This one constraint prevents
-- the "charged twice" support ticket.
CREATE UNIQUE INDEX idx_notifications_dedup ON notifications (dedup_key);

-- Many-to-many: digests aggregate multiple Events into one Notification.
CREATE TABLE notification_events (
    notification_id UUID NOT NULL REFERENCES notifications (id) ON DELETE CASCADE,
    event_id        UUID NOT NULL,
    PRIMARY KEY (notification_id, event_id)
);

CREATE INDEX idx_notification_events_by_event ON notification_events (event_id);

-- In-app inbox query: unread, newest first, unexpired.
CREATE INDEX idx_notifications_inbox
    ON notifications (recipient_id, rendered_at DESC)
    WHERE read_at IS NULL;
```

The unique index on `dedup_key` is the cheapest correctness mechanism in a notification system. It converts "we might send twice" into a database-enforced invariant, independent of how many workers, retries, or upstream hops exist.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Store Events separately from Notifications | One table / two tables | Two. Different retention, different mutability, different owners. Merging them makes replay and template fixes impossible |
| Persist rendered content | Render per attempt / render once and store | Render once. Re-rendering on retry produces content drift when templates or entity state change between attempts |
| Message persistence | Persist every Message / persist only Delivery Attempts | Persist Delivery Attempts with enough envelope metadata to reconstruct the Message. Storing every serialized envelope of every attempt is expensive and rarely read |
| Dedup scope | Per Event / per (Event, Recipient, Channel) | Per (Event, Recipient, Channel). Per-Event dedup breaks multi-channel and fan-out; coarser scope suppresses legitimate sends |
| Event→Notification cardinality | Enforce 1:1 / allow N:M via join table | Allow N:M. Digests and suppression make 1:1 false in every mature product |
| Naming in the producing domain | `notifyUser()` / `publish(event)` | `publish(event)`. A domain service that names a Channel has absorbed a concern it cannot correctly own |

## Interview Angle

- Using "message," "event," and "notification" interchangeably is the fastest way to lose credibility in a notification-system interview. Defining the three in one sentence each, with the 1:N:M cardinality, immediately establishes the opposite.
- "The same Event fires twice — is that a problem?" has a two-part answer: harmless for idempotent state updates, a support ticket for a Notification that says money moved. Idempotency is a property of the effect, not the Event.
- A frequent follow-up is the digest requirement ("batch these into a daily summary"). A design with a 1:1 Event↔Notification assumption cannot absorb it without a schema change — mentioning the join table before being asked shows the model was built for it.
- "The template had a typo — how do you fix the emails already sent?" tests whether Events were stored separately from rendered content. If only rendered bodies exist, the answer is "we cannot re-render," which is the wrong answer.
- Stating that retries reuse the stored `renderedBody` rather than re-rendering is a small detail that signals having debugged content drift in production.

## Key Takeaways

- Event = a fact; Message = the envelope carrying it; Notification = rendered user-facing content derived from one or more Events. Three entities, three lifetimes, three owners.
- Cardinality is 1 Event → N Messages → M Notifications, with N and M independent of each other and of 1; digests make M < 1 per Event, multi-channel makes M > 1.
- Idempotency is a property of the effect, not of the Event. An idempotent state update and a non-idempotent SMS can derive from the same Event.
- Deduplication on the notification path must be scoped per (Event, Recipient, Channel) — the granularity at which a duplicate is user-visible — and enforced by a unique index.
- Render once and persist the rendered content; retries reuse it. Re-rendering per attempt causes content drift when templates or entity state change.
- A producing domain service that mentions email, SMS, push, or templates has crossed a boundary it cannot correctly own.
- Next: [Domain Boundaries](../08-domain-boundaries/README.md) draws that boundary explicitly.
