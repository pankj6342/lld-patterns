# Layered Architecture

> Where does the code that accepts an Event stop, and the code that delivers a Notification begin?

**Depends on:** [Universal Event Lifecycle](../../part-1-foundations/02-universal-event-lifecycle/README.md), [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Event](../../part-2-domain-model/02-event/README.md), [Subscription](../../part-2-domain-model/04-subscription/README.md), [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Notification](../../part-2-domain-model/08-notification/README.md)
**Used by:** [Broker Architectures](../02-broker-architectures/README.md), [Multi-Channel Routing](../06-multi-channel-routing/README.md), [API Design](../07-api-design/README.md), [Background Workers and Scaling](../10-background-workers-and-scaling/README.md)

## Core Idea

Part II named the entities. Architecture assigns them to layers, and the layers are not chosen for tidiness — they are chosen because each one fails differently, scales differently, and has a different latency budget. Every event or notification system decomposes into four layers: **ingestion**, **routing**, **delivery**, and **persistence**. Collapsing any two of them means one layer's failure mode becomes another layer's outage.

## Concept

### The one architectural invariant: accept, then process

An SMS gateway being down must never cause a `POST /events` to fail. That single sentence forces the entire architecture. The Publisher's request and the Recipient's Delivery are separated by a durable boundary, and everything downstream of that boundary is asynchronous.

This is why the [Event](../../part-2-domain-model/02-event/README.md) is immutable and recorded before anything is routed: the record *is* the contract that processing will eventually happen. Ingestion returns `202 Accepted` with an event ID, not `200 OK` with a delivery result.

```mermaid
flowchart TD
    P[Publisher] -->|"POST /events"| I[Ingestion layer]
    I -->|append| L[(Event log)]
    I -.->|"202 + eventId"| P
    L --> R[Routing layer]
    R -->|"resolve Subscriptions,<br/>Preference, Template"| PL[Delivery plan]
    PL --> D[Delivery layer]
    D -->|Channel adapters| X[Email / SMS / Push / Webhook]
    D --> LED[(Delivery ledger)]
    R --> LED
```

### Layer 1 — Ingestion

Ingestion owns everything between "a Publisher has something to say" and "the system has durably recorded it." Its responsibilities are narrow on purpose:

- Authenticate the Publisher and authorize it for the target [Topic](../../part-2-domain-model/03-topic-and-channel/README.md).
- Validate the payload against a schema, rejecting synchronously (`400`) — schema errors are the Publisher's bug and must not be discovered hours later by a delivery worker.
- Check the [Deduplication](../07-api-design/README.md) key so a retried publish does not create a second Event.
- Build the Message envelope (event ID, type, occurred-at, partition key, trace context) around the payload.
- Append durably and return.

Ingestion has the strictest availability requirement in the system and the loosest correctness requirement — it does not need to know a single thing about Channels, Recipients, or Templates. This makes it cheap to scale horizontally: it is stateless apart from the dedup store lookup.

### Layer 2 — Routing

Routing turns one Event into a set of *intended* Deliveries. It is a pure planning step:

1. Find every [Subscription](../../part-2-domain-model/04-subscription/README.md) on the Topic and evaluate its filter against the Event.
2. Expand each matching Subscription into concrete [Recipients](../../part-1-foundations/09-glossary-and-decision-framework/README.md) — one Subscription may represent a single webhook endpoint or a million users. This is [Fan-out](../04-fan-out-strategies/README.md).
3. Consult [Preference](../../part-2-domain-model/10-preference/README.md) to decide which Channels are eligible, and apply quiet hours and per-Recipient caps ([Rate Limiting and Throttling](../08-rate-limiting-and-throttling/README.md)).
4. Render the [Template](../../part-2-domain-model/09-template/README.md) for the chosen Channel, producing a [Notification](../../part-2-domain-model/08-notification/README.md).
5. Persist one pending Delivery Attempt per (Notification, Channel) pair.

Routing is CPU- and database-bound, deterministic, and fast — tens of milliseconds. Critically, routing is **side-effect free with respect to the outside world**, so re-running it after a crash is harmless as long as Delivery Attempt creation is idempotent on `(event_id, recipient_id, channel)`.

### Layer 3 — Delivery

Delivery executes one Delivery Attempt against one Channel and records the outcome. It owns the provider adapters, the timeout budget, the retry schedule, the circuit breaker around a failing provider, and the interpretation of [Acknowledgment](../../part-1-foundations/06-delivery-guarantees/README.md).

Delivery is IO-bound, slow (hundreds of milliseconds to seconds), and dependent on third parties it does not control. It is the only layer that produces irreversible external side effects, which is why its retry semantics are entirely different from routing's.

### Layer 4 — Persistence

Four logically distinct stores, which may or may not be four physical systems:

| Store | Contents | Access pattern |
|---|---|---|
| Event log | Immutable Events / Messages | Append-heavy, sequential read by routing |
| Subscription registry | Topics, Subscriptions, filters | Read-heavy, tiny, cacheable ([Caching](../09-caching/README.md)) |
| Delivery ledger | Delivery Attempts and their status | Write-heavy, queried by recipient and by status |
| Dead letter store | Exhausted Messages ([Dead Letter](../../part-2-domain-model/11-dead-letter/README.md)) | Low volume, manual/batch replay |

### Why routing and delivery must not be one layer

This is the split engineers collapse most often, and the consequences are concrete:

| Property | Routing | Delivery |
|---|---|---|
| Bound by | CPU, database | Network, third-party provider |
| Latency | 10-50 ms | 200 ms - 10 s |
| Retry cost | Free (no external side effect) | Dangerous (may duplicate a real SMS) |
| Failure blast radius | All Events on the Topic | One Channel only |
| Scaling driver | Events per second × fan-out width | Deliveries per second per Channel |

If a single worker resolves Subscriptions *and* calls Twilio, then a Twilio latency spike consumes the worker pool that also handles Email and in-app Notifications. Separating them lets each Channel have its own worker pool, its own concurrency cap, and its own circuit breaker — the design developed in [Background Workers and Scaling](../10-background-workers-and-scaling/README.md).

## Model / Design

### Dependency direction

Dependencies point strictly downward and inward: ingestion knows nothing about delivery; delivery knows nothing about Subscriptions. The delivery layer receives a fully-resolved Delivery Attempt — Channel chosen, recipient address resolved, body rendered — and nothing else. This rule is what makes it possible to add a new Channel without touching routing logic, and to add a new routing rule without redeploying delivery workers.

```mermaid
flowchart LR
    subgraph Boundaries
      A["Ingestion<br/>out: EventEnvelope"] --> B["Routing<br/>out: DeliveryPlan"]
      B --> C["Delivery<br/>out: DeliveryOutcome"]
    end
```

Each arrow is a durable queue, not a method call. In a small system that queue is a database table polled by a worker; in a large system it is a broker topic ([Broker Architectures](../02-broker-architectures/README.md)). The architecture is identical either way — only the transport changes.

### The three boundary contracts

```java
package com.handbook.events.pipeline;

// Ingestion output: the immutable envelope carrying the Event.
public record EventEnvelope(
        UUID eventId,
        String eventType,
        String topic,
        String partitionKey,
        Instant occurredAt,
        String dedupKey,
        JsonNode payload) {}

// Routing output: fully resolved intent, no external calls yet.
public record DeliveryPlan(UUID eventId, List<PlannedDelivery> deliveries) {}

public record PlannedDelivery(
        UUID deliveryAttemptId,
        UUID recipientId,
        ChannelType channel,
        String destination,      // email address, phone, device token, URL
        RenderedContent content, // already Template-rendered
        int priority) {}

// Delivery output: what the Channel said.
public sealed interface DeliveryOutcome {
    record Acknowledged(UUID deliveryAttemptId, String providerMessageId) implements DeliveryOutcome {}
    record RetryableFailure(UUID deliveryAttemptId, String reason, Duration retryAfter) implements DeliveryOutcome {}
    record PermanentFailure(UUID deliveryAttemptId, String reason) implements DeliveryOutcome {}
}
```

The `sealed interface` on `DeliveryOutcome` is deliberate: the retryable/permanent distinction is a closed set, and making it a compiler-enforced closed set prevents the classic bug of treating a `404 Unknown recipient` as retryable and burning the whole retry budget on it.

## Code

```java
@Service
public class EventIngestionService {

    private final EventRepository events;
    private final DeduplicationStore dedup;
    private final EventPublisher toRouting;   // queue or broker

    public EventIngestionService(EventRepository events,
                                DeduplicationStore dedup,
                                EventPublisher toRouting) {
        this.events = events;
        this.dedup = dedup;
        this.toRouting = toRouting;
    }

    @Transactional
    public IngestResult accept(PublishCommand cmd) {
        return dedup.firstSeen(cmd.dedupKey())
                .map(existingEventId -> IngestResult.duplicate(existingEventId))
                .orElseGet(() -> {
                    EventEnvelope envelope = EventEnvelope.from(cmd);
                    events.append(envelope);          // durable
                    toRouting.publish(envelope);      // same transaction via outbox
                    return IngestResult.accepted(envelope.eventId());
                });
    }
}
```

`events.append` and `toRouting.publish` inside one transaction is the dual-write problem in miniature; the correct implementation writes to an outbox table, covered in [Saga and Outbox for Reliable Publishing](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md).

## Database

The handoff between layers is visible in the schema. Ingestion writes `events`; routing writes `delivery_attempts` with `status = 'PENDING'`; delivery transitions that status.

```sql
CREATE TABLE events (
    id             UUID PRIMARY KEY,
    topic          VARCHAR(128) NOT NULL,
    event_type     VARCHAR(128) NOT NULL,
    partition_key  VARCHAR(128),
    dedup_key      VARCHAR(200),
    payload        JSONB NOT NULL,
    occurred_at    TIMESTAMPTZ NOT NULL,
    ingested_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX uq_events_dedup ON events(topic, dedup_key)
    WHERE dedup_key IS NOT NULL;

CREATE TABLE delivery_attempts (
    id             UUID PRIMARY KEY,
    event_id       UUID NOT NULL REFERENCES events(id),
    recipient_id   UUID NOT NULL,
    channel        VARCHAR(32) NOT NULL,
    status         VARCHAR(32) NOT NULL,     -- PENDING, IN_FLIGHT, ACKED, FAILED, DEAD
    attempt_no     INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The claim query for delivery workers; partial index keeps it O(due rows).
CREATE INDEX idx_delivery_due ON delivery_attempts(channel, next_attempt_at)
    WHERE status IN ('PENDING', 'FAILED');

CREATE UNIQUE INDEX uq_delivery_once
    ON delivery_attempts(event_id, recipient_id, channel);
```

`uq_delivery_once` is what makes routing safely re-runnable: a crashed routing worker that replays the same Event cannot create a second Delivery Attempt for the same Recipient and Channel.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Layer deployment | Four modules in one service | Four independently deployed services | Start with modules and separate queues; split to services only when Channel providers force independent scaling |
| Routing timing | Route eagerly at ingest | Route lazily at read time | Eager for notifications with Channels; lazy for high-fan-out feeds ([Fan-out Strategies](../04-fan-out-strategies/README.md)) |
| Inter-layer transport | Database table as queue | External broker | Table-as-queue is correct up to a few thousand deliveries/sec and vastly easier to debug |
| Template rendering | In routing | In delivery | Routing — keeps delivery workers free of business logic and makes rendered content auditable |
| Ingestion response | `202` + event ID | `200` + delivery status | `202`, always; a synchronous delivery status couples Publisher availability to provider availability |

## Interview Angle

- The first thing to say out loud is the accept-then-process boundary. Candidates who design a synchronous `sendNotification()` that calls the SMS provider inline have failed the question in the first two minutes, regardless of what they build afterwards.
- Naming the routing/delivery split *and the reason* (side-effect-free vs side-effectful, CPU-bound vs IO-bound) is a strong senior signal. "Two layers because it's cleaner" is not.
- Expect the probe: "what happens if the routing worker crashes halfway through fanning out to 500 000 Recipients?" The answer is the unique constraint on `(event_id, recipient_id, channel)` plus resumable fan-out — not a distributed transaction.
- A common wrong answer is putting Preference and Template lookups in the delivery layer "because that's where they're used." They are used to *decide and render*, which is planning; delivery should receive bytes and an address.

## Key Takeaways

- Four layers — ingestion, routing, delivery, persistence — separated by durable queues, because each has a different failure mode, latency budget, and scaling driver.
- Ingestion's job is to validate, deduplicate, durably record, and return `202`; it must know nothing about Channels.
- Routing is side-effect-free planning and therefore safely replayable; delivery produces irreversible external effects and therefore needs retry budgets and circuit breakers.
- Dependencies point one way only: delivery receives a fully resolved Delivery Attempt and never queries the Subscription registry.
- A unique constraint on `(event_id, recipient_id, channel)` is the cheapest possible defence against duplicate Notifications from replayed routing.
