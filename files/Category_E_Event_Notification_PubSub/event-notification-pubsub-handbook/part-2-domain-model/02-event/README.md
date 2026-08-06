# Event

> The immutable root of the entire chain: what belongs in an Event, what must never be in one, and why schema versioning is not optional.

**Depends on:** [Entities, Aggregates, Relationships](../01-entities-aggregates-relationships/README.md), [Part I — Event Models](../../part-1-foundations/04-event-models/README.md), [Part I — Message vs Event vs Notification](../../part-1-foundations/07-message-vs-event-vs-notification/README.md)
**Used by:** [Topic and Channel](../03-topic-and-channel/README.md), [Notification](../08-notification/README.md), [State Machines](../12-state-machines/README.md)

## Core Idea

An Event is a record of a fact that already happened. That single property — pastness — dictates everything else: it cannot be mutated, it cannot be cancelled, it carries no instruction about what should be done with it, and it must be interpretable years later by code that has since been rewritten. Everything downstream in this book (Fan-out, Delivery, Retry, Idempotency) is only sound because the Event itself never changes.

## Concept

### Why immutability is structural, not stylistic

If an Event can be mutated after publication, three guarantees collapse simultaneously. Deduplication breaks, because two Deliveries carrying "the same" Event may now carry different bytes, so the Subscriber cannot tell a retry from a new fact. Replay breaks, because reprocessing history no longer reproduces the original outcome. And auditability breaks, because the record of what the system believed at time *T* has been overwritten by what it believes now.

The practical rule: an Event is written exactly once. A correction is a *new* Event (`OrderAddressCorrected`), never an edit. A cancellation is a new Event (`OrderCancelled`), never a delete. This is the same discipline a ledger uses, and for the same reason.

```mermaid
flowchart LR
    A["OrderPlaced<br/>v1, t=10:00"] --> B["OrderAddressCorrected<br/>v1, t=10:04"] --> C["OrderCancelled<br/>v1, t=11:30"]
    A -.->|"WRONG: UPDATE events SET payload=..."| X["mutated OrderPlaced"]
    X -.-> Y["Deduplication, replay,<br/>and audit all break"]
```

### Naming: past tense, domain language, no verbs of intent

`OrderPlaced`, `PaymentCaptured`, `SensorThresholdExceeded`, `BuildFailed`. Not `PlaceOrder` (that is a command), not `SendEmail` (that is an instruction dressed up as an Event), not `OrderUpdate` (which says nothing about what changed).

The test is simple: if the name describes something the Publisher wants a Subscriber to *do*, it is a command, and commands do not belong on a fan-out Topic. Commands have exactly one legitimate handler and a caller who cares about the result; Events have zero or many handlers and a Publisher who is indifferent. Part I's [Message vs Event vs Notification](../../part-1-foundations/07-message-vs-event-vs-notification/README.md) drew this line; the naming convention is how it is enforced day to day.

### Two clocks: `occurredAt` versus `recordedAt`

Every Event needs both. `occurredAt` is when the fact happened in the world, assigned by the source. `recordedAt` is when the system durably accepted it, assigned by the ingest layer. They differ, sometimes by hours — an IoT sensor buffers readings while offline, a mobile client queues Events in airplane mode, an Outbox row sits unpublished during a deployment.

Business logic reads `occurredAt`. Operations, retention, and partition scans read `recordedAt`. Systems that store only one field eventually discover they needed the other, usually while debugging an incident. Clock skew between the two is a genuine distributed-systems problem, deferred to [Clock Drift and Event Ordering](../../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md).

### Fat versus thin payloads

| | Thin (identifiers only) | Fat (full state snapshot) |
|---|---|---|
| Payload | `{"orderId": "..."}` | `{"orderId": "...", "total": 4200, "items": [...], "customer": {...}}` |
| Subscriber must call back to source | Yes | No |
| Survives source-system change | Poorly | Well |
| Replay fidelity | Broken — callback returns *today's* state | Correct — snapshot is historical truth |
| Payload size | Tiny | Large; can exceed broker limits |
| Coupling | High (Subscriber needs source API + auth) | Low |

The default should be fat enough to be independently useful. A thin Event forces every Subscriber into a synchronous callback to the Publisher, which reintroduces exactly the coupling and availability dependency that publishing an Event was supposed to remove — and worse, it silently corrupts replay, because the callback returns current state rather than state as of `occurredAt`.

The pragmatic middle ground is the **claim check**: put the small, stable, universally needed fields inline and a reference (URL plus content hash) to a large blob in object storage. Useful when payloads include images, log bodies, or multi-megabyte device telemetry.

### Schema versioning

`schemaVersion` is a required field, not an optional nicety, because Events outlive the code that produced them. A consumer written today will, during a replay from a six-month-old retention window, encounter payload shapes it has never seen. Without a version discriminator, that consumer must guess the shape from the presence or absence of fields — a heuristic that fails silently.

Two rules keep versioning cheap:

1. **Additive changes only within a major version.** Adding an optional field is a compatible change; renaming, removing, or retyping a field is not, and requires a new version.
2. **Type name plus version is the contract identity.** `OrderPlaced.v2` is a different contract from `OrderPlaced.v1`, and both may be in flight simultaneously. Consumers declare which versions they understand.

### The payload is not a place for delivery state

The most frequent modelling error, restated here because it recurs: `deliveryStatus`, `retryCount`, `sentToEmail`, and `readAt` are not Event fields. They are properties of a [Delivery Attempt](../07-delivery-attempt/README.md) or a [Notification](../08-notification/README.md). Putting them on the Event both mutates the immutable and makes Fan-out unrepresentable — with three Subscribers, one status column has no correct value.

## Model / Design

```mermaid
classDiagram
    class Event~T~ {
        <<immutable>>
        +UUID id
        +String type
        +int schemaVersion
        +String source
        +String partitionKey
        +Instant occurredAt
        +Instant recordedAt
        +Map~String,String~ headers
        +T payload
        +String correlationId
        +String causationId
    }
```

### Fields

| Field | Type | Required | Notes |
|---|---|---|---|
| `id` | UUID (v7) | Yes | Also the Deduplication key. Generated by the Publisher, not the broker |
| `type` | String | Yes | Past-tense domain name, e.g. `order.placed` |
| `schemaVersion` | int | Yes | Contract discriminator; see above |
| `source` | String | Yes | Logical origin (`checkout-service`, `device/AB12`) — the only trace of the Publisher |
| `partitionKey` | String | No | Ordering scope; see [Topic and Channel](../03-topic-and-channel/README.md) |
| `occurredAt` | Instant | Yes | Domain time, assigned at the source |
| `recordedAt` | Instant | Yes | Ingest time, assigned by the system |
| `headers` | Map | No | Transport/routing metadata: tenant, tracing, content-type |
| `payload` | JSON / Avro | Yes | The fact itself |
| `correlationId` | String | No | Groups all Events in one business flow |
| `causationId` | String | No | The `id` of the Event that directly caused this one |

`correlationId` and `causationId` together turn a flat Event stream into a traceable causal graph — the difference between "an email was not sent" and "the email was not sent because `PaymentCaptured` never arrived, because `OrderPlaced` was rejected by schema validation." They cost two indexed columns and repay that cost the first time an incident is debugged.

## Code

```java
package com.handbook.events.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * An immutable fact. Records give us final fields and value equality for free;
 * defensive copying in the constructor closes the mutable-map loophole.
 */
public record Event<T>(
        UUID id,
        String type,
        int schemaVersion,
        String source,
        String partitionKey,
        Instant occurredAt,
        Instant recordedAt,
        Map<String, String> headers,
        T payload,
        String correlationId,
        String causationId
) {
    public Event {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("Event type is required");
        }
        if (occurredAt == null) {
            throw new IllegalArgumentException("occurredAt is required");
        }
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    /** Publisher-side factory: id and recordedAt are assigned here, never by callers. */
    public static <T> Event<T> of(String type, int schemaVersion, String source, T payload) {
        Instant now = Instant.now();
        return new Event<>(UUID.randomUUID(), type, schemaVersion, source,
                null, now, now, Map.of(), payload, null, null);
    }

    /** Derivation, not mutation: returns a new Event carrying this one as its cause. */
    public <U> Event<U> derive(String newType, int newSchemaVersion, U newPayload) {
        Instant now = Instant.now();
        return new Event<>(UUID.randomUUID(), newType, newSchemaVersion, this.source,
                this.partitionKey, now, now, this.headers, newPayload,
                this.correlationId != null ? this.correlationId : this.id.toString(),
                this.id.toString());
    }
}
```

There is deliberately no `withStatus`, no setter, and no builder that can reopen a constructed Event. `derive` is the only "change" operation, and it produces a new identity — the code-level expression of the ledger discipline described above.

```java
public sealed interface EventPayload permits OrderPlaced, PaymentCaptured, BuildFailed { }

public record OrderPlaced(String orderId, String customerId, long totalMinorUnits,
                          List<LineItem> items) implements EventPayload { }
```

A sealed hierarchy makes the set of known payload types closed and exhaustively switchable — valuable when routing logic must handle every type or fail loudly on an unknown one.

## Database

```sql
CREATE TABLE events (
    id              UUID        PRIMARY KEY,
    topic_id        UUID        NOT NULL REFERENCES topics(id),
    type            VARCHAR(255) NOT NULL,
    schema_version  INT         NOT NULL DEFAULT 1,
    source          VARCHAR(255) NOT NULL,
    partition_key   VARCHAR(255),
    payload         JSONB       NOT NULL,
    headers         JSONB       NOT NULL DEFAULT '{}'::jsonb,
    correlation_id  VARCHAR(128),
    causation_id    UUID,
    occurred_at     TIMESTAMPTZ NOT NULL,
    recorded_at     TIMESTAMPTZ NOT NULL DEFAULT now()
) PARTITION BY RANGE (recorded_at);

CREATE TABLE events_2026_08 PARTITION OF events
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

CREATE INDEX idx_events_topic_time    ON events (topic_id, recorded_at DESC);
CREATE INDEX idx_events_type_version  ON events (type, schema_version);
CREATE INDEX idx_events_correlation   ON events (correlation_id) WHERE correlation_id IS NOT NULL;
CREATE INDEX idx_events_partition_key ON events (topic_id, partition_key, occurred_at)
    WHERE partition_key IS NOT NULL;

-- Immutability enforced in the database, not just by convention.
CREATE RULE events_no_update AS ON UPDATE TO events DO INSTEAD NOTHING;
CREATE RULE events_no_delete AS ON DELETE TO events DO INSTEAD NOTHING;
```

Three decisions worth naming. Partitioning is on `recorded_at`, not `occurred_at`, because retention and purging are operational concerns keyed to when the system took custody — an Event with a six-month-old `occurred_at` arriving today must land in today's partition or it lands in a partition that has already been dropped. `payload` is `JSONB` rather than a normalized set of columns because the schema varies per `type` and normalizing it would require a table per Event type; the tradeoff is that payload-field queries need expression indexes. And the `RULE` statements make immutability a database guarantee rather than a code review comment — purging happens by `DROP TABLE` on the whole partition, which bypasses the delete rule.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Payload shape | Thin (IDs only) | Fat (state snapshot) | Fat by default; claim check for large blobs |
| Payload storage | `JSONB` | Normalized columns per type | `JSONB` — schema varies per type and must tolerate versions |
| Serialization | JSON | Avro/Protobuf with registry | JSON below ~10k events/s; schema registry above it, for enforced compatibility |
| Time fields | `occurredAt` only | Both `occurredAt` and `recordedAt` | Both, always |
| Versioning | Version field on Event | Version in the type name (`OrderPlaced.v2`) | Field; the name stays stable for querying and metrics |
| Immutability enforcement | Code convention | DB rules/triggers plus code | Both — the convention is violated eventually |

## Interview Angle

- "Design the Event" is really a test of whether the candidate says "immutable" without prompting, and can explain what breaks if it is not: Deduplication, replay, and audit.
- Proposing `status` or `retryCount` on the Event is a hard signal against. Delivery state is per-Subscription; with Fan-out, one status column is unrepresentable.
- Naming discipline is a cheap, high-value signal: past-tense Event names versus imperative command names shows the candidate understands who owns the decision to act.
- Volunteering `schemaVersion` and explaining the additive-compatibility rule pre-answers the standard follow-up "how do you evolve this Event in two years?"
- If asked "fat or thin payload?", the strongest answer is not a preference but the replay argument: a thin Event plus callback returns *today's* state, which makes historical replay wrong rather than merely slow.

## Key Takeaways

- An Event is a past-tense, immutable fact; corrections and cancellations are new Events, never edits or deletes.
- `id` is Publisher-generated and doubles as the Deduplication key, which is why UUID identity is functional rather than stylistic.
- Store both `occurredAt` (domain time) and `recordedAt` (ingest time); business logic uses the first, operations use the second.
- Prefer fat payloads: a thin Event forces a synchronous callback that reintroduces coupling and silently breaks replay.
- `schemaVersion` is mandatory, with additive-only evolution inside a major version.
- Delivery status never belongs on the Event — it belongs on [Delivery Attempt](../07-delivery-attempt/README.md).
- Next: [Topic and Channel](../03-topic-and-channel/README.md) covers where Events are published and how Notifications physically travel.
