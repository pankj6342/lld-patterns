# Subscription

> The entity that makes Fan-out possible: a durable, filterable registration of interest that outlives the Subscriber process holding it.

**Depends on:** [Event](../02-event/README.md), [Topic and Channel](../03-topic-and-channel/README.md), [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Part I — Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md)
**Used by:** [Publisher](../05-publisher/README.md), [Subscriber and Consumer](../06-subscriber-and-consumer/README.md), [Delivery Attempt](../07-delivery-attempt/README.md), [State Machines](../12-state-machines/README.md)

## Core Idea

A Subscription is the join between a [Topic](../03-topic-and-channel/README.md) and a [Subscriber](../06-subscriber-and-consumer/README.md), plus everything the delivery machinery needs to know: what subset of Events to deliver, where to deliver them, how far the Subscriber has progressed, and what to do on failure. It is the only entity in the domain that holds per-consumer state, which is precisely why the [Event](../02-event/README.md) can remain immutable and consumer-agnostic.

## Concept

### Why the Subscription, not the Event, holds progress

With three Subscribers on one Topic, "has this Event been delivered?" has three different answers. Progress is therefore a property of the (Topic, Subscriber) pair — the Subscription — not of the Event.

```mermaid
flowchart LR
    T["Topic: commerce.order<br/>offsets 0..1000"]
    T --> S1["Subscription A<br/>cursor=1000 (caught up)"]
    T --> S2["Subscription B<br/>cursor=840 (lagging)"]
    T --> S3["Subscription C<br/>cursor=0 (paused)"]
```

This is the mechanism behind independent consumption: Subscriber B being slow or broken has no effect on A, and C can be resumed from where it stopped. Two representations of progress exist:

- **Cursor / offset based** (Kafka, Kinesis): the Subscription stores a single integer per partition. Cheap — one row regardless of volume — but it forces sequential processing within a partition and cannot express "message 840 failed but 841 succeeded."
- **Per-message acknowledgment** (SQS, RabbitMQ, most notification systems): each in-flight Message has its own state. Expressive enough for out-of-order Acknowledgment and per-message retry, at the cost of storing state per Message.

The choice is not stylistic. Cursor-based Subscriptions give strong Ordering and weak per-message error isolation; per-message Subscriptions give the reverse. [Part IV](../../part-4-distributed-systems/04-ordering-guarantees/README.md) develops the consequences.

### Durable versus ephemeral

| | Durable | Ephemeral |
|---|---|---|
| Survives Subscriber restart | Yes | No |
| Events published while disconnected | Retained and delivered on reconnect | Lost |
| Progress state | Persisted (`cursor` / ack table) | In memory only |
| Delivery Guarantee achievable | At-least-once | At-most-once |
| Storage cost | Grows with lag | Zero |
| Typical use | Webhook delivery, order fulfilment, billing | Live dashboards, chat presence, log tailing, Redis pub-sub |

Durability is the difference between "the Subscriber must eventually see every Event" and "the Subscriber wants whatever is happening now." A live dashboard that reconnects should show current state, not replay ninety minutes of backlog — ephemeral is correct there, and paying for durability would be actively harmful. A billing pipeline that misses an Event has lost revenue — durability is non-negotiable.

The trap is offering only durable Subscriptions and then discovering that a reconnecting browser tab triggers a multi-thousand-Event replay storm, or offering only ephemeral ones and discovering during a deployment that Events published in the 40-second restart window are gone forever.

### Filters: pushing selectivity to the broker

A Subscription without a filter forces the Subscriber to receive everything and discard most of it. When a Topic carries a million Events per hour and a Subscriber cares about 200, that is a 5000× waste of delivery attempts, network, and Subscriber CPU.

Filter expressiveness sits on a spectrum:

```mermaid
flowchart TD
    A["Type match<br/>type = 'order.cancelled'"] --> B["Header/attribute match<br/>tenant = 'acme' AND priority = 'HIGH'"]
    B --> C["Payload predicate<br/>payload.total > 10000"]
    C --> D["Arbitrary expression / script<br/>user-supplied code"]
    A -.->|"cheap, indexable"| E[Broker-side]
    B -.->|"cheap, indexable"| E
    C -.->|"requires payload parse"| F[Broker-side, costly]
    D -.->|"unbounded cost, security risk"| G[Subscriber-side only]
```

The defensible line is: **attribute-based filtering on the broker, payload-predicate filtering only on indexed JSONB fields, arbitrary expressions never.** SNS and EventBridge draw the line in roughly this place, and for good reason — a filter is evaluated once per (Event × Subscription), so its cost is multiplied by the Fan-out factor. A filter that takes 2 ms and a Topic with 500 Subscriptions costs a full second of CPU per Event.

Filters must also be **total and deterministic**. A filter that throws on an Event whose payload lacks an expected field must be defined to evaluate false, not to crash the dispatcher, and certainly not to be retried forever. Filter evaluation errors are a Subscription-level operational metric, not a delivery failure.

### What else the Subscription must carry

Beyond topic, subscriber, and filter, four fields earn their place because omitting them forces the information into code:

- **Delivery mode** (push or pull) — the same Topic legitimately serves push webhooks and pull-based batch consumers. Per Part I's [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), this is a per-Subscription property, not a per-Topic one.
- **Retry policy reference** — max attempts and backoff differ wildly between a webhook to a flaky third party (many attempts, long backoff) and an internal in-process handler (few attempts, immediate).
- **DLQ target** — inherited from the Topic by default, overridable per Subscription for consumers that want their poison messages isolated.
- **Max in-flight** — the per-Subscription concurrency ceiling, which is the primary Backpressure lever ([Part IV](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)).

### Uniqueness and idempotent subscribe

`UNIQUE (topic_id, subscriber_id)` is the right constraint for most systems, and it makes `subscribe()` naturally idempotent — a Subscriber that re-registers on startup (extremely common) gets its existing Subscription back rather than accumulating duplicates. Without this constraint, a service that restarts under a crash loop creates one Subscription per restart, and every Event is then delivered to it dozens of times. This is one of the most common real production incidents in homegrown pub-sub systems.

Where a Subscriber genuinely needs two Subscriptions to one Topic with different filters, the constraint becomes `UNIQUE (topic_id, subscriber_id, name)` with a caller-supplied Subscription name — still idempotent, still bounded.

## Model / Design

```mermaid
classDiagram
    class Subscription {
        +UUID id
        +String name
        +UUID topicId
        +UUID subscriberId
        +String filterExpression
        +boolean durable
        +DeliveryMode deliveryMode
        +SubscriptionStatus status
        +int maxInFlight
        +UUID retryPolicyId
        +String dlqTopicName
        +Instant createdAt
        +Instant pausedAt
    }
    class SubscriptionCursor {
        +UUID subscriptionId
        +int partition
        +long committedOffset
        +Instant updatedAt
    }
    class SubscriptionStatus {
        <<enumeration>>
        ACTIVE
        PAUSED
        ERRORED
        CANCELLED
    }
    Subscription "1" *-- "many" SubscriptionCursor
    Subscription "1" --> "1" SubscriptionStatus
```

### Fields

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary identity; appears on every Delivery Attempt |
| `name` | String | Human-meaningful, unique within (topic, subscriber) |
| `topicId` | UUID | The Topic being subscribed to |
| `subscriberId` | UUID | The registering Subscriber |
| `filterExpression` | String, nullable | Null means "all Events on this Topic" |
| `durable` | boolean | Governs whether progress is persisted |
| `deliveryMode` | enum | `PUSH` or `PULL` |
| `status` | enum | `ACTIVE`, `PAUSED`, `ERRORED`, `CANCELLED` |
| `maxInFlight` | int | Concurrency ceiling / Backpressure lever |
| `retryPolicyId` | UUID | Reference to a named retry policy |
| `dlqTopicName` | String, nullable | Defaults to the Topic's DLQ |
| `pausedAt` | Instant, nullable | Set when a circuit breaker or operator pauses delivery |

`ERRORED` is distinct from `PAUSED` deliberately: `PAUSED` is intentional (operator or circuit breaker), `ERRORED` means the system disabled the Subscription itself — typically because the endpoint has returned permanent failures for an extended window. Collapsing them loses the distinction between "someone turned this off" and "this is broken," which is the first question asked during an incident.

## Code

```java
package com.handbook.events.subscription;

public sealed interface EventFilter permits MatchAll, TypeFilter, AttributeFilter, AndFilter {
    boolean matches(Event<?> event);
}

record MatchAll() implements EventFilter {
    public boolean matches(Event<?> event) { return true; }
}

record TypeFilter(Set<String> types) implements EventFilter {
    public boolean matches(Event<?> event) { return types.contains(event.type()); }
}

record AttributeFilter(String header, String expected) implements EventFilter {
    public boolean matches(Event<?> event) {
        return expected.equals(event.headers().get(header));
    }
}

record AndFilter(List<EventFilter> parts) implements EventFilter {
    public boolean matches(Event<?> event) {
        return parts.stream().allMatch(f -> f.matches(event));
    }
}
```

A sealed interface with four cases, rather than a string expression evaluated at runtime, is the deliberate choice: the filter grammar is closed, every case is cheap and total, and there is no path to arbitrary code execution. Filters are parsed from their stored string form once at Subscription load and cached.

```java
@Service
public class SubscriptionService {

    private final SubscriptionRepository repository;

    public SubscriptionService(SubscriptionRepository repository) {
        this.repository = repository;
    }

    /** Idempotent by (topic, subscriber, name) — safe to call on every Subscriber startup. */
    @Transactional
    public Subscription subscribe(SubscribeCommand cmd) {
        return repository
                .findByTopicIdAndSubscriberIdAndName(cmd.topicId(), cmd.subscriberId(), cmd.name())
                .map(existing -> existing.withFilter(cmd.filterExpression()))
                .orElseGet(() -> repository.save(Subscription.create(cmd)));
    }

    @Transactional
    public void pause(UUID subscriptionId, String reason) {
        Subscription s = repository.findById(subscriptionId)
                .orElseThrow(() -> new SubscriptionNotFoundException(subscriptionId));
        s.pause(reason);   // guarded: only ACTIVE -> PAUSED is legal
    }
}
```

Note that `subscribe` updates the filter on an existing Subscription rather than rejecting the call. This makes deployment of a Subscriber with a changed filter a no-op configuration convergence rather than a manual migration — the pattern real systems settle on.

## Database

```sql
CREATE TABLE subscriptions (
    id                UUID PRIMARY KEY,
    name              VARCHAR(128) NOT NULL,
    topic_id          UUID NOT NULL REFERENCES topics(id),
    subscriber_id     UUID NOT NULL REFERENCES subscribers(id),
    filter_expression TEXT,
    durable           BOOLEAN NOT NULL DEFAULT TRUE,
    delivery_mode     VARCHAR(16) NOT NULL DEFAULT 'PUSH'
                          CHECK (delivery_mode IN ('PUSH', 'PULL')),
    status            VARCHAR(32) NOT NULL DEFAULT 'ACTIVE'
                          CHECK (status IN ('ACTIVE','PAUSED','ERRORED','CANCELLED')),
    max_in_flight     INT NOT NULL DEFAULT 10 CHECK (max_in_flight > 0),
    retry_policy_id   UUID,
    dlq_topic_name    VARCHAR(255),
    paused_at         TIMESTAMPTZ,
    paused_reason     TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (topic_id, subscriber_id, name)
);

-- The hot path: "who should receive this Event?" on every publish.
CREATE INDEX idx_subscriptions_dispatch ON subscriptions (topic_id)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_subscriptions_subscriber ON subscriptions (subscriber_id);

-- Cursor state, separate table: written far more often than the Subscription itself.
CREATE TABLE subscription_cursors (
    subscription_id  UUID NOT NULL REFERENCES subscriptions(id) ON DELETE CASCADE,
    partition        INT  NOT NULL,
    committed_offset BIGINT NOT NULL DEFAULT 0,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (subscription_id, partition)
);
```

The partial index on `status = 'ACTIVE'` is the single most performance-relevant line in this schema: the dispatch path runs on every published Event and must never scan cancelled or paused rows. Separating `subscription_cursors` from `subscriptions` matters for the same reason described in [Chapter 1](../01-entities-aggregates-relationships/README.md) — offset commits happen thousands of times more often than configuration changes, and mixing them puts write pressure and row bloat on the table that the dispatch path reads.

`ON DELETE CASCADE` is safe here and only here: cursors are worthless without their Subscription, so this is intra-aggregate, not a cross-aggregate FK.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Progress tracking | Cursor per partition | Per-message ack | Cursor for high-throughput ordered streams; per-message for notification and webhook delivery |
| Durability | Durable only | Both durable and ephemeral | Offer both — dashboards must not replay backlogs |
| Filter evaluation site | Broker | Subscriber | Broker for type/attribute filters; the Fan-out multiplier makes Subscriber-side filtering wasteful |
| Filter grammar | Sealed set of predicates | Arbitrary expression language | Sealed — bounded cost, no injection surface |
| Uniqueness | `(topic, subscriber)` | `(topic, subscriber, name)` | With `name`, so multiple filtered Subscriptions are possible while subscribe stays idempotent |
| Paused vs errored | One `DISABLED` status | Distinct `PAUSED` and `ERRORED` | Distinct — "who turned this off" is the first incident question |
| Cursor storage | Column on `subscriptions` | Separate table | Separate — write rates differ by orders of magnitude |

## Interview Angle

- The strongest opening move when asked to design pub-sub is to introduce Subscription as its own entity holding per-consumer state, and to state why: it is what keeps the Event immutable under Fan-out.
- "What happens when a Subscriber is offline for an hour?" is a durability question. The answer must distinguish durable from ephemeral Subscriptions rather than assuming one.
- Idempotent subscribe is an easy point most candidates miss. Mention the crash-loop scenario: without a uniqueness constraint, a restarting service accumulates Subscriptions and multiplies delivery.
- If asked where filtering happens, do not say "in the Subscriber." Say broker-side, and justify it with the Fan-out multiplier — one filter evaluation per Event per Subscription.
- Naming `maxInFlight` on the Subscription pre-answers the Backpressure follow-up in [Part IV](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md).

## Key Takeaways

- Subscription is the (Topic, Subscriber) join plus all per-consumer state: filter, progress, delivery mode, retry policy, DLQ target, and concurrency ceiling.
- Progress lives on the Subscription, never on the Event — this is what makes independent Fan-out possible.
- Durable Subscriptions retain Events across disconnection and enable at-least-once; ephemeral ones do not and give at-most-once. Both are legitimate.
- Filter broker-side with a closed, total, cheap grammar; the cost of a filter is multiplied by the Fan-out factor.
- Make `subscribe` idempotent with a uniqueness constraint, or a crash-looping Subscriber will multiply delivery.
- Keep cursor state in its own table and index the dispatch path with `WHERE status = 'ACTIVE'`.
- Next: [Publisher](../05-publisher/README.md) covers the producing side and why it must know nothing about any of this.
