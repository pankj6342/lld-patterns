# Publisher

> A role, not an entity — and its defining property is ignorance: a Publisher that knows who its Subscribers are has already broken the architecture.

**Depends on:** [Event](../02-event/README.md), [Topic and Channel](../03-topic-and-channel/README.md), [Subscription](../04-subscription/README.md)
**Used by:** [Subscriber and Consumer](../06-subscriber-and-consumer/README.md), [Part III — Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Part IV — Saga and Outbox](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)

## Core Idea

A Publisher produces an [Event](../02-event/README.md) and writes it to a [Topic](../03-topic-and-channel/README.md). It does not know how many Subscribers exist, who they are, whether they succeeded, or whether any exist at all. This ignorance is the entire value proposition of pub-sub: it is what lets a fourth consumer be added without touching the producing service. The Publisher's contract is narrow and absolute — *the Event is durably recorded on the Topic* — and everything past that point belongs to [Subscription](../04-subscription/README.md) and [Delivery Attempt](../07-delivery-attempt/README.md).

## Concept

### Why Publisher is not persisted

[Chapter 1](../01-entities-aggregates-relationships/README.md) classified Publisher as a role. The reason is that a Publisher has no state the system needs to remember between calls. What the system needs to remember is *which origin produced each Event*, and that is the `source` field on the Event itself.

A `publishers` table is a recurring over-modelling instinct with real costs: it adds a registration workflow before a service can emit anything, it adds a join on the ingest hot path, and it creates a referential dependency that blocks decommissioning an old service while its historical Events still exist. What genuinely needs to exist for a multi-tenant system is an API credential mapping a caller to a tenant and an authorization scope — an identity and access concern, not a domain entity.

### The ignorance rule and how it is violated

```mermaid
flowchart TD
    subgraph Wrong["Violation — Publisher knows Subscribers"]
        W1[OrderService] -->|"call inventory API"| W2[InventoryService]
        W1 -->|"call email API"| W3[EmailService]
        W1 -->|"call analytics API"| W4[AnalyticsService]
    end
    subgraph Right["Correct — Publisher knows only the Topic"]
        R1[OrderService] -->|"publish order.placed"| R2["Topic commerce.order"]
        R2 --> R3[Subscription: inventory]
        R2 --> R4[Subscription: notifier]
        R2 --> R5[Subscription: analytics]
    end
```

The left shape has three properties the right shape does not: adding a consumer requires changing `OrderService`; `OrderService`'s latency is the sum of all three downstream calls; and `OrderService`'s availability is the product of all three availabilities. The right shape has one dependency and one failure mode.

Violations are rarely as blatant as the left diagram. The subtle ones are more common and more damaging:

| Violation | How it appears | Why it is a violation |
|---|---|---|
| Consumer-named Topics | `order.placed.for.analytics` | The consumer's identity is encoded in the producer's namespace |
| Publisher waits for processing | `publish()` blocks until all Subscribers ack | Publisher latency and availability now depend on every Subscriber |
| Instruction payloads | Event `type` is `SendConfirmationEmail` | The Publisher has decided what the consumer should do |
| Conditional publish | `if (analyticsEnabled) publish(...)` | The Publisher is reasoning about a specific consumer's existence |
| Per-consumer payload variants | `payload.includeAnalyticsFields = true` | The Event's shape is now coupled to a consumer |
| Publisher reads delivery status | `publish()` returns `deliveredToEmail: false` | Delivery outcome is per-Subscription and none of the Publisher's business |

The `SendConfirmationEmail` case deserves emphasis because it is the most frequent. The Publisher's job is to state that an order was placed. Whether that warrants an email is a policy decision owned by the notification Subscriber, mediated by [Preference](../10-preference/README.md). A Publisher that emits `SendConfirmationEmail` has taken that decision on itself, and the "generic" notification system it feeds is now a dumb SMTP proxy with a queue in front of it.

### The contract: what `publish` actually guarantees

`publish()` returns successfully if and only if the Event is durably recorded on the Topic and will be delivered to matching Subscriptions *eventually*. It does not mean any Subscriber has seen it, and it does not mean any Subscriber will succeed. If a Publisher needs to know an outcome, that outcome is itself an Event flowing back on another Topic — never a return value.

Failures the Publisher must handle are exactly two: the broker is unreachable, and the Event was rejected as invalid (schema violation, unknown Topic, payload too large). The second is a bug and should fail loudly at the call site. The first is transient and needs a durability decision, which is where the Outbox pattern enters.

### The dual-write problem

The hardest genuine problem on the publishing side is atomicity between a state change and its Event.

```mermaid
sequenceDiagram
    participant S as OrderService
    participant DB as Database
    participant B as Broker
    S->>DB: INSERT order (committed)
    S->>B: publish(OrderPlaced)
    Note over B: broker unreachable
    S--xB: failure
    Note over S,DB: Order exists. Event does not.<br/>The system is now permanently inconsistent.
```

Reversing the order does not help — it produces Events for orders that were never persisted, which is worse. There is no ordering of two independent writes that is atomic. The resolution is the **Outbox pattern**: write the Event into an `outbox` table in the *same local transaction* as the state change, and let a separate relay publish from that table.

```java
@Transactional
public Order placeOrder(PlaceOrderCommand cmd) {
    Order order = orderRepository.save(Order.from(cmd));
    outbox.append(Event.of("order.placed", 1, "order-service",
            new OrderPlaced(order.id(), order.customerId(), order.totalMinorUnits(), order.items())));
    return order;   // one transaction: order and Event commit or roll back together
}
```

The relay reads unpublished outbox rows and publishes them at-least-once, which is why the Event `id` doubles as the Deduplication key. Full mechanics, including relay failure modes and change-data-capture alternatives, are in [Part IV](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md).

### Synchronous, asynchronous, and batched publishing

| Mode | Publisher latency | Durability on crash | Use when |
|---|---|---|---|
| Synchronous, await broker ack | Full round trip (5–50 ms) | Safe — caller knows | Financial, audit, or legally material Events |
| Fire-and-forget | Microseconds | Events in the in-memory buffer are lost | High-volume telemetry where sampling loss is acceptable |
| Batched with periodic flush | Amortised | Unflushed batch lost | Logging and metrics pipelines |
| Outbox relay | Local transaction only | Safe — durable in the local DB | Any Event that must not diverge from a state change |

The Logging Framework case in [Part VI](../../part-6-case-studies/01-logging-framework/README.md) is the clearest illustration of the fire-and-forget end: `log.info(...)` must never block a request thread, and losing the last few buffered lines on a hard crash is an accepted cost. A payment Event sits at the opposite end.

Regardless of mode, the Publisher-side buffer is a Backpressure decision. A bounded buffer that blocks when full slows the Publisher (correct for durability-sensitive Events); a bounded buffer that drops when full protects the Publisher (correct for telemetry); an unbounded buffer converts a broker outage into an out-of-memory crash and is never correct.

## Model / Design

The Publisher is an interface, and the only entity it touches is the Event.

```mermaid
classDiagram
    class EventPublisher {
        <<interface>>
        +publish(Event~?~ event) PublishReceipt
        +publishAll(List~Event~?~~ events) List~PublishReceipt~
    }
    class PublishReceipt {
        +UUID eventId
        +String topicName
        +int partition
        +long offset
        +Instant recordedAt
    }
    class BrokerEventPublisher
    class OutboxEventPublisher
    class InProcessEventPublisher
    EventPublisher <|.. BrokerEventPublisher
    EventPublisher <|.. OutboxEventPublisher
    EventPublisher <|.. InProcessEventPublisher
    EventPublisher --> PublishReceipt
```

`PublishReceipt` is deliberately minimal: identity, placement, and time. There is no subscriber count, no delivery status, and no per-Channel result — including any of those would leak Subscriber knowledge back into the Publisher and make the interface unimplementable by `InProcessEventPublisher`, where no such information exists.

## Code

```java
package com.handbook.events.publish;

public interface EventPublisher {
    PublishReceipt publish(Event<?> event);
    default List<PublishReceipt> publishAll(List<Event<?>> events) {
        return events.stream().map(this::publish).toList();
    }
}

public record PublishReceipt(UUID eventId, String topicName, int partition,
                             long offset, Instant recordedAt) { }
```

```java
@Component
public class OutboxEventPublisher implements EventPublisher {

    private final OutboxRepository outbox;
    private final TopicRegistry topics;

    public OutboxEventPublisher(OutboxRepository outbox, TopicRegistry topics) {
        this.outbox = outbox;
        this.topics = topics;
    }

    /**
     * Joins the caller's transaction. No broker call happens here — that is the point.
     * MANDATORY propagation makes accidental non-transactional use fail immediately.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Override
    public PublishReceipt publish(Event<?> event) {
        Topic topic = topics.resolve(event.type())
                .orElseThrow(() -> new UnknownTopicException(event.type()));
        int partition = topic.partitionFor(event.partitionKey());
        outbox.append(new OutboxRecord(event.id(), topic.name(), partition, event));
        return new PublishReceipt(event.id(), topic.name(), partition, -1L, event.recordedAt());
    }
}
```

`offset = -1` encodes "not yet assigned by the broker" honestly rather than fabricating a value. `Propagation.MANDATORY` is the enforcement mechanism for the whole Outbox guarantee: a caller that forgets `@Transactional` gets an exception at the first call in development, not a silent loss of atomicity in production.

```java
@Component
public class BufferedEventPublisher implements EventPublisher {

    private final EventPublisher delegate;
    private final BlockingQueue<Event<?>> buffer = new ArrayBlockingQueue<>(10_000);
    private final OverflowPolicy overflowPolicy;

    @Override
    public PublishReceipt publish(Event<?> event) {
        if (!buffer.offer(event)) {
            switch (overflowPolicy) {
                // Backpressure: slow the Publisher down. See Part IV Ch. 9.
                case BLOCK -> awaitCapacity(event);
                // Load shedding: protect the Publisher, accept loss.
                case DROP_NEWEST -> droppedCounter.increment();
                case FAIL_FAST -> throw new PublishRejectedException(event.id());
            }
        }
        return PublishReceipt.buffered(event.id());
    }
}
```

The bounded queue with an explicit overflow policy is the whole design. There is no `UNBOUNDED` case, because that choice is never correct — it only defers the failure to a worse place.

## Database

The Publisher itself has no table. The Outbox does:

```sql
CREATE TABLE event_outbox (
    id             UUID        PRIMARY KEY,          -- same value as the Event id
    topic_name     VARCHAR(255) NOT NULL,
    partition      INT         NOT NULL,
    event_type     VARCHAR(255) NOT NULL,
    schema_version INT         NOT NULL,
    source         VARCHAR(255) NOT NULL,
    partition_key  VARCHAR(255),
    payload        JSONB       NOT NULL,
    headers        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at    TIMESTAMPTZ NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ,
    publish_attempts INT       NOT NULL DEFAULT 0
);

-- The relay's only query: unpublished rows, oldest first, in partition order.
CREATE INDEX idx_outbox_unpublished ON event_outbox (partition_key, created_at)
    WHERE published_at IS NULL;
```

Reusing the Event `id` as the outbox primary key means the relay can publish at-least-once with no extra bookkeeping — a redelivered row carries the same Deduplication key. The partial index keeps the relay's polling query proportional to the backlog rather than to total history, and including `partition_key` first preserves per-key publish order when the relay drains in batches.

Note the absence of a `status` enum. `published_at IS NULL` carries the same information with fewer states and no possibility of a row being marked `PUBLISHED` without a timestamp.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Publisher persistence | `publishers` table with FK | `source` string on the Event | `source` string — Publishers are stateless roles |
| Publish atomicity | Direct broker call | Outbox in local transaction | Outbox whenever the Event must not diverge from a state change |
| Publish mode | Synchronous ack | Fire-and-forget / batched | Synchronous for material Events; batched for telemetry and logs |
| Buffer overflow | Unbounded queue | Bounded with block/drop/fail | Bounded, always; pick the policy per Event class |
| Return value | Rich (subscriber count, delivery status) | Minimal receipt | Minimal — anything more leaks Subscriber knowledge |
| Topic resolution | Publisher passes Topic name explicitly | Registry maps Event type to Topic | Registry — keeps Topic naming policy in one place |
| Schema validation | At publish time | At consume time | Publish time; rejecting a bad Event at the source is far cheaper than poisoning *N* Subscriptions |

## Interview Angle

- The dual-write problem is the highest-value thing to raise unprompted. "How do you guarantee the order and the Event both exist?" separates candidates who have operated event systems from those who have only drawn them.
- If a design has the producing service calling three downstream services and calls it event-driven, the interviewer is waiting for the candidate to notice. Name the coupling: adding a consumer requires a producer change.
- `SendEmail` as an Event type is a trap worth failing loudly. Events state facts; the decision to send is the consumer's, mediated by Preference.
- Asked what `publish()` returns, the correct answer is "a receipt, not a result" — delivery outcome is per-Subscription and asynchronous.
- Mentioning that the publish buffer must be bounded, and naming the overflow policy, is a concrete operational signal most candidates skip.

## Key Takeaways

- Publisher is a role, not a persisted entity; the only durable trace of it is `source` on the Event.
- Its defining property is ignorance of Subscribers — count, identity, success, and existence.
- `publish()` guarantees durable recording on the Topic and nothing about delivery; outcomes come back as Events, never as return values.
- The dual-write problem has no ordering-based solution; the Outbox pattern makes the state change and the Event one local transaction.
- Publish mode is a durability decision per Event class: synchronous for material Events, batched or fire-and-forget for telemetry.
- Publisher-side buffers must be bounded with an explicit block/drop/fail policy; unbounded buffers turn broker outages into crashes.
- Next: [Subscriber and Consumer](../06-subscriber-and-consumer/README.md) covers the receiving side and the distinction the two words carry.
