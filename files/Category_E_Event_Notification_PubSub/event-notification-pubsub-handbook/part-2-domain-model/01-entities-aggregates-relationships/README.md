# Entities, Aggregates, Relationships

> Which nouns in an event system are real entities, which are merely values, and where the transactional boundaries sit.

**Depends on:** [Part I — Understanding Event-Driven and Notification Systems](../../part-1-foundations/01-understanding-event-driven-and-notification-systems/README.md), [Part I — Universal Event Lifecycle](../../part-1-foundations/02-universal-event-lifecycle/README.md), [Part I — Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)
**Used by:** every chapter in Part II, and [Part III — Layered Architecture](../../part-3-architecture/01-layered-architecture/README.md)

## Core Idea

Part I established the vocabulary: an Event is published to a Topic, a Subscription expresses interest, a Delivery hands it over, an Acknowledgment closes it out. This chapter turns that vocabulary into a persistable domain model with explicit aggregate boundaries. The single most consequential decision made here is that **Event, Subscription, Notification, and Dead Letter are four separate aggregates** — not one object graph — because each has a different lifetime, a different write pattern, and a different consistency requirement.

## Concept

### Three clusters, not one model

Every production event system splits into three clusters of entities that happen to be connected by identifiers but are almost never written in the same transaction.

```mermaid
flowchart LR
    subgraph Ingest["Ingest side — write-once, high volume"]
        E[Event]
        T[Topic]
    end
    subgraph Routing["Routing side — slow-changing config"]
        SB[Subscriber]
        S[Subscription]
        TP[Template]
        PR[Preference]
    end
    subgraph Delivery["Delivery side — high churn, mutable status"]
        N[Notification]
        DA[Delivery Attempt]
        DL[Dead Letter]
    end
    Ingest --> Routing --> Delivery
```

The ingest cluster is append-only and enormous: millions of Events per day, never updated after insert. The routing cluster is small and read-heavy: a Subscription or a Preference row changes when a human clicks a toggle, and is then read on every single Event. The delivery cluster is both large and mutable: each Delivery Attempt is written once but its parent Notification's `status` is updated repeatedly as attempts fail and retry.

Conflating these clusters is the most common modelling error in this domain. A schema that stores `delivery_status` as a column on the `events` table forces an update to an append-only, partitioned, high-volume table on every retry, and it makes the same Event undeliverable-per-subscriber impossible to represent when Fan-out is involved.

### The entity inventory

| Entity | Kind | Lifetime | Mutable after create? |
|---|---|---|---|
| **Event** | Aggregate root | Retention window (hours to years) | Never |
| **Topic** | Aggregate root (config) | Lifetime of the system | Rarely (config edits) |
| **Channel** | Value / catalog enum | Static | No |
| **Subscriber** | Aggregate root | Lifetime of the consuming service | Rarely |
| **Subscription** | Aggregate root | Until unsubscribed | Filter and status change |
| **Publisher** | Not an entity — a role | N/A | N/A |
| **Notification** | Aggregate root | Days to months | Status changes |
| **Delivery Attempt** | Child entity of Notification (or Subscription-delivery) | Same as parent | Effectively no |
| **Template** | Aggregate root | Long, versioned | New versions, not edits |
| **Preference** | Aggregate root (per Recipient) | Lifetime of the user | Frequently |
| **Dead Letter** | Aggregate root | Until replayed or purged | Status changes |

Two entries deserve immediate justification.

**Publisher is a role, not an entity.** A Publisher is whatever code path calls `publish()`. Persisting a `publishers` table is a common over-modelling instinct; what actually needs persisting is the `source` field *on the Event* (see [Event](../02-event/README.md)) plus, if the system is multi-tenant, an API credential that identifies the caller. Chapter 5 develops this argument fully.

**Channel is a value, not an entity.** `EMAIL`, `SMS`, `PUSH`, `WEBHOOK`, `IN_APP` is a closed set that changes at the speed of engineering work, not at the speed of data. It belongs in an enum and a small reference table for join integrity, not in a mutable configuration aggregate. What *is* an entity is the per-Recipient address on that Channel (an email address, a device token), which lives with [Preference](../10-preference/README.md).

### Aggregate boundaries

An aggregate boundary answers one question: what must be transactionally consistent? Applying that test:

- **Event** stands alone. Its payload and metadata are written atomically at publish time. Nothing else needs to be in that transaction — which is exactly why the Outbox pattern works (covered in [Part IV](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)).
- **Notification owns its Delivery Attempts.** When attempt #3 fails and the Notification moves to `FAILED`, both facts must land together, or an observer sees a `PENDING` Notification with an exhausted retry budget.
- **Subscription references, never owns, Subscriber and Topic.** A Subscriber may hold hundreds of Subscriptions; loading all of them to change one filter is a design smell.
- **Dead Letter is its own aggregate**, deliberately decoupled from Notification, because its purpose is to outlive the failed delivery pipeline and support replay long after the original context is gone.

The relationships that cross aggregate boundaries are always by ID, never by object reference. This is what allows the delivery cluster to live in a different database — or a different service — from the routing cluster, which [Part III](../../part-3-architecture/01-layered-architecture/README.md) exploits.

## Model / Design

```mermaid
erDiagram
    TOPIC ||--o{ EVENT : "receives"
    TOPIC ||--o{ SUBSCRIPTION : "has"
    SUBSCRIBER ||--o{ SUBSCRIPTION : "holds"
    EVENT ||--o{ NOTIFICATION : "derives"
    RECIPIENT ||--o{ NOTIFICATION : "addressed to"
    RECIPIENT ||--o{ PREFERENCE : "owns"
    TEMPLATE ||--o{ NOTIFICATION : "renders"
    NOTIFICATION ||--o{ DELIVERY_ATTEMPT : "owns"
    SUBSCRIPTION ||--o{ DELIVERY_ATTEMPT : "owns"
    DELIVERY_ATTEMPT ||--o| DEAD_LETTER : "escalates to"
    CHANNEL ||--o{ NOTIFICATION : "carried on"
```

Read the two `DELIVERY_ATTEMPT` parents carefully: a Delivery Attempt exists in both halves of the domain. In the pub-sub half, an attempt targets a Subscription (push a Message to a Subscriber's endpoint). In the notification half, an attempt targets a Notification (send an email to a Recipient). These are the same concept — one try, with an outcome — so the book models them as one entity with a polymorphic parent rather than two near-identical tables. [Delivery Attempt](../07-delivery-attempt/README.md) argues this out and shows the schema.

### The class view

```mermaid
classDiagram
    class Event {
        +UUID id
        +String type
        +JsonNode payload
        +Instant occurredAt
        +String source
        +int schemaVersion
    }
    class Topic {
        +UUID id
        +String name
        +int partitionCount
        +Duration retention
    }
    class Subscription {
        +UUID id
        +UUID topicId
        +UUID subscriberId
        +String filterExpression
        +boolean durable
        +SubscriptionStatus status
    }
    class Notification {
        +UUID id
        +UUID eventId
        +String recipientId
        +Channel channel
        +UUID templateId
        +NotificationStatus status
    }
    class DeliveryAttempt {
        +UUID id
        +int attemptNumber
        +AttemptStatus status
        +Instant attemptedAt
        +String errorCode
    }
    Topic "1" --> "*" Event
    Topic "1" --> "*" Subscription
    Event "1" --> "*" Notification
    Notification "1" *-- "*" DeliveryAttempt
    Subscription "1" --> "*" DeliveryAttempt
```

Note the composition diamond on `Notification *-- DeliveryAttempt` and the plain association everywhere else. That single symbol encodes the whole aggregate-boundary argument above.

### Identity strategy

All primary keys are UUIDs. This is not cargo-culting: Events are frequently generated at the edge (a mobile SDK, an IoT device, an outbox row in another service's database) before any central authority is available to hand out sequence numbers, and the Event's `id` doubles as the Deduplication key for [Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md). A client-generatable identifier is therefore a hard requirement, not a preference. Where time-ordered locality matters for index performance, UUIDv7 is preferred over UUIDv4.

## Database

The skeleton of the full schema, with the cross-aggregate references shown as deliberate non-constraints:

```sql
-- Ingest cluster (append-only, partitioned by time in Part IV)
CREATE TABLE topics (
    id               UUID PRIMARY KEY,
    name             VARCHAR(255) NOT NULL UNIQUE,
    partition_count  INT NOT NULL DEFAULT 1,
    retention_hours  INT NOT NULL DEFAULT 168,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE events (
    id               UUID PRIMARY KEY,
    topic_id         UUID NOT NULL REFERENCES topics(id),
    type             VARCHAR(255) NOT NULL,
    schema_version   INT NOT NULL DEFAULT 1,
    source           VARCHAR(255) NOT NULL,
    payload          JSONB NOT NULL,
    occurred_at      TIMESTAMPTZ NOT NULL,
    recorded_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Routing cluster (small, read-heavy)
CREATE TABLE subscribers (
    id               UUID PRIMARY KEY,
    name             VARCHAR(255) NOT NULL,
    endpoint         TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE subscriptions (
    id                UUID PRIMARY KEY,
    topic_id          UUID NOT NULL REFERENCES topics(id),
    subscriber_id     UUID NOT NULL REFERENCES subscribers(id),
    filter_expression TEXT,
    durable           BOOLEAN NOT NULL DEFAULT TRUE,
    status            VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (topic_id, subscriber_id)
);

-- Delivery cluster (high churn)
CREATE TABLE notifications (
    id               UUID PRIMARY KEY,
    event_id         UUID NOT NULL,          -- no FK: events may be in another store
    recipient_id     VARCHAR(128) NOT NULL,
    channel          VARCHAR(32) NOT NULL,
    template_id      UUID,
    status           VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

The missing foreign key on `notifications.event_id` is intentional and load-bearing. Events are retention-limited and often partitioned or archived; Notifications outlive them for audit purposes. A hard FK would either block Event purging or cascade-delete audit history. Cross-aggregate references are enforced by application invariants, not by the database.

## Tradeoffs

| Decision | Chosen | Alternative | Why |
|---|---|---|---|
| Delivery status location | Separate `delivery_attempts` + `notifications.status` | `status` column on `events` | Fan-out makes per-Event status meaningless; append-only Events stay append-only |
| Delivery Attempt parent | One table, polymorphic parent | Two tables (`subscription_deliveries`, `notification_deliveries`) | Retry/DLQ logic is identical; duplicating it duplicates bugs |
| Channel modelling | Enum + reference table | Full configuration aggregate | Channel set changes at engineering speed, not data speed |
| Publisher modelling | Role + `source` string on Event | `publishers` table with FK | Avoids a join and a registration workflow nobody asked for |
| Primary keys | UUID (v7 preferred) | BIGSERIAL | Client-side generation required for edge publishing and Deduplication keys |
| Cross-aggregate FKs | Omitted deliberately | Enforced FKs everywhere | Allows independent retention, partitioning, and service splits |

## Interview Angle

- Drawing the ER diagram with delivery status on the Event is the single most common domain-model mistake and is immediately visible. Say out loud that Events are immutable and that delivery state is per-Subscription/per-Notification.
- Being asked "why is there no `publishers` table?" is a test of whether the candidate distinguishes roles from entities. The answer is that a Publisher has no state the system needs to remember beyond the `source` recorded on each Event.
- Strong candidates volunteer the aggregate boundary reasoning ("Notification owns its attempts; Subscription only references its Subscriber") before being asked about transactions, because it pre-answers the consistency follow-up.
- If asked to justify UUID over auto-increment, the winning answer is Deduplication and edge generation, not "distributed systems need UUIDs."

## Key Takeaways

- The domain splits into three clusters with different write profiles: append-only ingest, slow-changing routing config, high-churn delivery state. Model and store them separately.
- Event, Topic, Subscription, Notification, Template, Preference, and Dead Letter are aggregate roots; Delivery Attempt is a child; Publisher is a role and Channel is a value.
- Notification owns its Delivery Attempts transactionally; every other relationship crosses an aggregate boundary and is by ID only.
- Cross-aggregate foreign keys are deliberately omitted so Events can be purged and clusters can be split across stores.
- UUID identity is a functional requirement here because the Event `id` is also the Deduplication key.
- Next: [Event](../02-event/README.md) develops the root of the entire chain field by field.
