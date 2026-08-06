# Event Models

> What shapes can an Event take, what belongs in its envelope, and how much state should it carry?

**Depends on:** [Understanding Event-Driven and Notification Systems](../01-understanding-event-driven-and-notification-systems/README.md), [Universal Event Lifecycle](../02-universal-event-lifecycle/README.md), [Classification Framework](../03-classification-framework/README.md)
**Used by:** [Channel Models](../05-channel-models/README.md), [Message vs Event vs Notification](../07-message-vs-event-vs-notification/README.md), [Event](../../part-2-domain-model/02-event/README.md), [Event-Driven Architecture and CQRS](../../part-3-architecture/05-event-driven-architecture-and-cqrs/README.md)

## Core Idea

An Event is a **fact asserted in the past tense, immutable once created, addressed to no one in particular**. Those three properties are not stylistic preferences — each one is load-bearing. Past tense means it cannot be rejected. Immutability means it can be replayed and cached. Being unaddressed is what makes fan-out possible.

Most design bugs in event systems trace back to violating one of the three: publishing a request disguised as an Event, mutating an Event in flight, or embedding a recipient in an Event that should have been broadcast.

## Concept

### Four Event shapes

The word "event" covers four distinct kinds of payload with different contracts. Mixing them on one Topic is a reliable source of confusion.

| Shape | Example | Tense | Recipients | May the receiver refuse? |
|---|---|---|---|---|
| **Domain Event** | `OrderPaid`, `SeatReleased`, `TemperatureThresholdCrossed` | Past | Unknown, many | No — the fact already happened |
| **Command** | `ChargeCard`, `SendEmail`, `ReserveSeat` | Imperative | Exactly one, known | Yes — it can be rejected or fail |
| **Integration Event** | `order.paid.v2` published on a public Topic | Past | Other bounded contexts | No |
| **Notification-triggering Event** | `ShipmentDelayed` consumed by the notifier | Past | The notification domain | No, but may be suppressed |

**Domain Event.** Emitted inside a bounded context when state changes. Its schema is owned by the producing context and may be rich, since consumers are within the same team's control.

**Command.** Structurally a Message travelling over a Channel, but semantically the opposite of an Event: it is addressed, it expresses intent rather than history, and it can fail meaningfully. It belongs on a point-to-point queue, not a fan-out Topic. `SendWelcomeEmail` on a Topic with three Subscriptions sends three emails.

**Integration Event.** A Domain Event deliberately narrowed and versioned for external consumption. The distinction is contractual, not structural: an Integration Event's schema is a public API, so it excludes internal fields, uses stable identifiers rather than internal primary keys, and changes only additively. Publishing raw Domain Events across context boundaries couples every consumer to internal refactors.

**Notification-triggering Event.** A Domain or Integration Event that the notification domain has decided is user-relevant. It is not a different data shape; the label marks a *routing* decision. Keeping it distinct prevents the common error of producing services deciding *how* users get told — see [Domain Boundaries](../08-domain-boundaries/README.md).

```mermaid
flowchart TD
    DS[Domain Service] -->|Domain Event| IT[Internal Topic]
    IT --> P[Projection / read model]
    IT --> AE[Anti-corruption + version mapping]
    AE -->|Integration Event| PT[Public Topic]
    PT --> EXT[External consumer]
    PT --> NOT[Notification domain]
    NOT -->|Command| CQ[Queue: SendEmail]
    CQ --> W[Email worker]
```

The shape changes as the fact crosses boundaries: Domain Event inside, Integration Event across, Command on the last hop where a specific action must happen exactly once to a specific target.

### Event vs state: the thin/thick spectrum

An Event carries a fact. How much of the resulting state it also carries is the most consequential schema decision, and it is a genuine spectrum:

```mermaid
flowchart LR
    T["Thin (notification-only)<br/>{orderId, occurredAt}"] --> M["Delta<br/>{orderId, status: PAID,<br/>previousStatus: PENDING}"]
    M --> F["Thick (state transfer)<br/>full order snapshot,<br/>lines, totals, address"]
```

**Thin Events** minimize coupling and payload size but force every Subscriber to call back to the producer to do anything useful. With six Subscribers, one publish becomes six read requests to the producing service — a read-amplification stampede at exactly the moment the producer is busiest. Thin Events also break replay: a callback made during replay returns *today's* state, not the state as of the Event.

**Thick Events** are self-contained: Subscribers need no callback, replay is faithful, and the producer is not a runtime dependency. The costs are real — larger payloads, and the schema of the producer's aggregate leaks into every consumer, so the producing team can no longer refactor freely.

The defensible default is the **delta shape**: identifiers, the specific fields that changed, their previous values where semantically useful, and a version or sequence number. It gives Subscribers enough to act without publishing the entire aggregate.

Two rules make this concrete:

- **Include what a Subscriber cannot obtain later.** The old value of a changed field, the actor who caused the change, and the effective timestamp are unrecoverable after the fact. Include them. The customer's current display name is recoverable; it does not belong in every Event.
- **Never include the recipient list.** `OrderPaid` must not contain `notifyEmails: [...]`. That is audience resolution, owned by the notification domain, and embedding it makes the Event un-reusable by any other Subscriber.

### The envelope

Every Message has two layers: **envelope** (metadata about the Event, used by infrastructure for routing, deduplication, tracing, ordering) and **payload** (the domain fact). The separation is what allows a broker, a retry worker, and a DLQ browser to operate on Messages without understanding any domain schema.

A minimal sufficient envelope:

| Field | Purpose | Consequence of omitting it |
|---|---|---|
| `id` | Unique Event identifier; the natural Deduplication key | Duplicate deliveries become undetectable |
| `type` | Fully-qualified Event name including version (`order.paid.v2`) | Consumers must sniff payload shape to dispatch |
| `source` | Producing service/context | Impossible to attribute a bad Event to an owner |
| `occurredAt` | When the fact happened in the domain | Only broker-arrival time is available, which reorders under retry |
| `publishedAt` | When it entered the Topic | Cannot measure publication lag separately from processing lag |
| `partitionKey` | Ordering scope (e.g. `orderId`) | No per-entity Ordering is possible |
| `correlationId` | Business transaction spanning many Events | Cannot reconstruct a multi-service flow during an incident |
| `causationId` | The `id` of the Event/command that caused this one | Cannot build a causal chain; loops are undiagnosable |
| `schemaVersion` | Payload contract version | Rolling deploys break on any schema change |

`occurredAt` versus `publishedAt` deserves emphasis. They differ by the outbox lag, the retry delay, and any queueing. Business logic and user-visible timestamps must use `occurredAt`; infrastructure SLOs must use `publishedAt`. Systems that keep only one timestamp eventually show users a delivery time as if it were an occurrence time — an SMS that says "your order shipped just now" for a shipment that happened 40 minutes ago.

The industry-standard envelope for this is **CloudEvents** (`id`, `source`, `type`, `subject`, `time`, `datacontenttype`, `data`). Adopting it, or a close variant, removes an entire category of bikeshedding and makes third-party tooling work.

### Naming and versioning

Event names are `<noun>.<past-tense-verb>.<version>`: `order.paid.v1`, `inventory.item.restocked.v1`, `sensor.threshold.crossed.v1`. Present-tense or imperative names (`order.pay`, `send.email`) are a signal the payload is actually a Command.

Granularity is the harder half of naming. `UserUpdated` with a full snapshot forces every Subscriber to diff to find out whether the email changed, and every Subscriber implements that diff slightly differently. `UserEmailChanged` states the fact. The rule: **name the Event after the smallest business fact a Subscriber could care about independently.** Over-coarse Events push logic into consumers; over-fine Events (`user.field42.changed`) leak internal structure. Business-meaningful transitions are the right granularity.

Because Events are immutable and durable, schema evolution is append-only within a version:

- **Additive change** (new optional field): same version. Consumers must ignore unknown fields — enforce this in the deserializer configuration, not by convention.
- **Breaking change** (field removed, type changed, semantics changed): new version, published in parallel with the old until every consumer migrates. Dual-publishing for a deprecation window is the cost of immutability, and it is cheaper than the alternative.
- **Never** reinterpret an existing field's meaning. Historical Events in a retained log were written under the old meaning and cannot be rewritten.

## Model / Design

```mermaid
classDiagram
    class EventEnvelope~T~ {
        UUID id
        String type
        String source
        String subject
        Instant occurredAt
        Instant publishedAt
        String partitionKey
        UUID correlationId
        UUID causationId
        int schemaVersion
        T payload
    }
    class DomainEvent {
        <<interface>>
        String eventType()
        String partitionKey()
    }
    class OrderPaid {
        UUID orderId
        UUID customerId
        Money amount
        String previousStatus
        long aggregateVersion
    }
    class Command {
        <<interface>>
        String target()
    }
    class SendEmailCommand {
        UUID notificationId
        String toAddress
        String templateId
    }
    DomainEvent <|.. OrderPaid
    Command <|.. SendEmailCommand
    EventEnvelope o-- DomainEvent
```

`Command` and `DomainEvent` are separate interfaces on purpose. A `Command` has a `target()`; a `DomainEvent` has a `partitionKey()` and no target. Making this distinction structural means a Command cannot be accidentally handed to a fan-out publisher — the compiler rejects it.

## Code

The envelope as a Java 21 record, with the payload type parameterized so infrastructure code can handle envelopes without knowing domain types:

```java
package com.handbook.events.model;

import java.time.Instant;
import java.util.UUID;

public record EventEnvelope<T>(
    UUID id,
    String type,                 // "order.paid.v2"
    String source,               // "orders-service"
    String subject,              // "order/8f3c..." — the entity the fact is about
    Instant occurredAt,          // domain time
    Instant publishedAt,         // infrastructure time
    String partitionKey,         // ordering scope
    UUID correlationId,
    UUID causationId,
    int schemaVersion,
    T payload
) {
    public EventEnvelope {
        if (id == null || type == null || occurredAt == null) {
            throw new IllegalArgumentException("envelope requires id, type, occurredAt");
        }
        if (publishedAt != null && publishedAt.isBefore(occurredAt)) {
            throw new IllegalArgumentException("publishedAt cannot precede occurredAt");
        }
    }
}
```

Domain Events as a sealed interface — the closed set gives exhaustive `switch` over Event types, which is how a Subscriber avoids silently ignoring a newly added Event:

```java
package com.handbook.events.model;

import java.util.UUID;

public sealed interface OrderEvent extends DomainEvent {

    UUID orderId();

    @Override default String partitionKey() { return orderId().toString(); }

    record OrderPlaced(UUID orderId, UUID customerId, Money total, long version)
        implements OrderEvent {
        @Override public String eventType() { return "order.placed.v1"; }
    }

    record OrderPaid(UUID orderId, UUID paymentId, Money amount, long version)
        implements OrderEvent {
        @Override public String eventType() { return "order.paid.v1"; }
    }

    record OrderShipped(UUID orderId, String carrier, String trackingId, long version)
        implements OrderEvent {
        @Override public String eventType() { return "order.shipped.v1"; }
    }
}
```

Consumer-side dispatch, where exhaustiveness is the point:

```java
void handle(OrderEvent event) {
    switch (event) {
        case OrderEvent.OrderPlaced p  -> reserveInventory(p);
        case OrderEvent.OrderPaid pd   -> releaseToFulfilment(pd);
        case OrderEvent.OrderShipped s -> updateTracking(s);
        // no default: adding a new OrderEvent breaks the build here, which is correct
    }
}
```

Tolerant reading is the other half of versioning. Unknown fields must not fail deserialization, or every additive producer change becomes a consumer outage:

```java
@Bean
ObjectMapper eventObjectMapper() {
    return new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)   // tolerant reader
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
}
```

## Database

Events are append-only, high-volume, and time-ordered — a textbook case for range partitioning by time, with `payload` as `JSONB` so the table schema does not change per Event type.

```sql
CREATE TABLE events (
    id              UUID        NOT NULL,
    type            TEXT        NOT NULL,
    source          TEXT        NOT NULL,
    subject         TEXT,
    partition_key   TEXT,
    correlation_id  UUID,
    causation_id    UUID,
    schema_version  INT         NOT NULL DEFAULT 1,
    occurred_at     TIMESTAMPTZ NOT NULL,
    published_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    payload         JSONB       NOT NULL,
    PRIMARY KEY (id, occurred_at)
) PARTITION BY RANGE (occurred_at);

CREATE TABLE events_2026_08 PARTITION OF events
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

-- Deduplication of republished Events (see Part IV).
CREATE UNIQUE INDEX idx_events_id ON events (id, occurred_at);

-- Replay a single entity's history in order.
CREATE INDEX idx_events_subject ON events (subject, occurred_at);

-- Consumer catch-up by type within a window.
CREATE INDEX idx_events_type_time ON events (type, occurred_at DESC);

-- Incident reconstruction across services.
CREATE INDEX idx_events_correlation ON events (correlation_id) WHERE correlation_id IS NOT NULL;
```

Two deliberate choices. There are no `UPDATE` paths and no soft-delete column: an Event is immutable, so correction is done by publishing a compensating Event (`order.payment.reversed.v1`), never by editing history. And partitioning is by `occurred_at` rather than `published_at`, so a partition can be detached and archived once the domain window is closed, independently of any republication lag.

```sql
-- Rebuild an aggregate's state from its Event history.
SELECT type, occurred_at, payload
FROM events
WHERE subject = 'order/8f3c1e2a-...' 
ORDER BY occurred_at, id;
```

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Payload thickness | Thin (ids only) / delta / thick (full state) | Delta by default. Thin causes callback stampedes and breaks replay fidelity; thick leaks the producer's aggregate schema into every consumer |
| Event granularity | Coarse (`UserUpdated`) / fine (`UserEmailChanged`) | Fine, at business-fact granularity. Coarse Events force every consumer to reimplement diffing |
| Schema format | JSON / Avro / Protobuf | JSON for external and low-volume Topics (debuggable, tolerant). Avro/Protobuf with a schema registry for high-volume internal Topics where size and enforced compatibility pay for the tooling |
| Versioning | In-place evolution / new `type` version | Additive changes in place; breaking changes get a new version with parallel publication. Never reinterpret an existing field |
| Commands on Topics | Allowed / forbidden | Forbidden. A Command on a fan-out Topic executes once per Subscription — the duplicate-email bug in its canonical form |
| Envelope | Custom / CloudEvents | CloudEvents or a close variant. The fields are not where differentiation happens, and standard tooling is worth more than a bespoke envelope |

## Interview Angle

- "Design the Event schema" is a test of whether the candidate separates envelope from payload. Producing one flat structure with `retryCount` next to `orderId` shows the layers were never distinguished.
- The thin-vs-thick question is a favorite because the naive answer (thin, "consumers can look it up") is wrong for a reason candidates rarely anticipate: read amplification against the producer, plus loss of replay fidelity. Naming both unprompted is strong signal.
- Expect "what if the payload schema changes?" Correct answer: tolerant readers for additive changes, a new `type` version with dual publication for breaking ones, and never rewriting historical Events.
- Naming an Event in the imperative (`SendNotification`) invites the follow-up "what happens with two Subscribers?" and the candidate has to discover the Event/Command confusion live. Get it right the first time.
- Mentioning `causationId` and `correlationId` signals real production experience — they matter only when debugging a multi-service flow at 3 a.m., so their presence implies having done it.

## Key Takeaways

- An Event is a past-tense, immutable, unaddressed fact. Violating any of the three produces a specific class of bug.
- Four shapes with different contracts: Domain Event (internal), Command (addressed, point-to-point, may fail), Integration Event (versioned public contract), notification-triggering Event (a routing label, not a new shape).
- Envelope carries routing/tracing/deduplication metadata; payload carries the domain fact. Infrastructure operates on the envelope alone.
- Default to delta payloads: identifiers, changed fields, previous values, version. Thin Events cause callback stampedes and break replay; thick Events leak producer schemas.
- Keep `occurredAt` and `publishedAt` separately — business logic uses domain time, SLOs use infrastructure time.
- Events are immutable: correct history with a compensating Event, never an `UPDATE`.
- Next: [Channel Models](../05-channel-models/README.md) covers the other side of the publish operation — the media Events and Notifications actually travel over.
