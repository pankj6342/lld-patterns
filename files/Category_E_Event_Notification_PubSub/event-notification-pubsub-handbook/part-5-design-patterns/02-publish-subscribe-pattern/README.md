# Publish-Subscribe Pattern

> What changes when a Topic name, rather than an object reference, is the only thing a Publisher and a Subscriber share?

**Depends on:** [Observer Pattern](../01-observer-pattern/README.md), [Part II — Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Part II — Subscription](../../part-2-domain-model/04-subscription/README.md), [Part III — Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Part I — Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md)
**Used by:** [Mediator and Event Bus](../09-mediator-and-event-bus/README.md), [Command Pattern](../08-command-pattern/README.md)

## Core Idea

Publish-Subscribe replaces the Observer's reference list with an addressable intermediary: the Publisher writes an Event to a named Topic, and the broker resolves which Subscriptions match. The Publisher and the Subscriber never hold a reference to each other, never need to exist at the same moment, and need not run in the same process. That indirection is what makes durable Subscriptions, Acknowledgment, Retry, and independent scaling of producer and consumer possible at all.

## Concept

### The one structural difference from Observer

In Observer, the arrow goes from subject to Subscriber directly. In Pub-Sub, both arrows point at the Topic.

```mermaid
flowchart LR
    subgraph Observer
        S1[Subject] --> O1[Listener A]
        S1 --> O2[Listener B]
    end
    subgraph PubSub
        P1[Publisher] -->|publish| T[(Topic: item.available)]
        T -->|deliver| C1[Subscription A]
        T -->|deliver| C2[Subscription B]
    end
```

Everything else — Fan-out, decoupled behaviour, multiple consumers — Observer already had. What the Topic adds is *temporal* and *spatial* decoupling. A Subscriber can register interest before any Event is published, be offline when one is, and still receive it later, because the Subscription is a durable record and the broker retains the Event.

### Why the indirection unlocks the rest of the chain

Once the broker sits in the middle, each remaining link of the core chain has somewhere to live:

| Capability | Requires the broker because... |
|---|---|
| Durable Subscription | Interest must outlive the Subscriber process; it is a row, not a field |
| Acknowledgment | Someone other than the Subscriber must track whether Delivery succeeded |
| Retry / DLQ | The Event must still exist after a failed Delivery, held by a third party |
| At-least-once Delivery Guarantee | Redelivery requires retained state neither side owns |
| Backpressure | The broker's queue depth is the signal; without it, the Publisher is blind |
| Independent scaling | Publisher throughput and Subscriber throughput are decoupled by a buffer |

None of these are available in Observer, and none of them are "extras" — they are the difference between best-effort in-process notification and a delivery system.

### Topic scoping is the real design decision

The pattern is trivial; naming Topics is not. Topic granularity determines Fan-out cost, filtering cost, and future flexibility, and it is very hard to change once external Subscribers depend on it.

| Topic design | Example | Consequence |
|---|---|---|
| One Topic per event type | `order.placed`, `order.cancelled` | Subscribers get only what they want; Topic count grows with the domain |
| One Topic per aggregate | `order` with a `type` header | Fewer Topics, Subscribers must filter; preserves per-order Ordering naturally |
| One Topic per consumer | `order.for-analytics` | Reintroduces coupling — the Publisher now knows its consumers. Anti-pattern |
| One firehose Topic | `events` | Every Subscriber reads everything; filtering cost becomes the bottleneck |

The default that ages best is one Topic per aggregate stream with the event type in a Message header, and Subscription-level filtering ([Part II — Subscription](../../part-2-domain-model/04-subscription/README.md)) doing the narrowing. It keeps per-aggregate Ordering intact — a property that per-event-type Topics destroy, because `order.placed` and `order.cancelled` for the same order land in different Topics with no relative Ordering guarantee.

### Delivery semantics the pattern must make explicit

Pub-Sub is a family, not a single behaviour. Two Subscriptions on the same Topic can want opposite things, and the pattern must express both:

```mermaid
flowchart TD
    T[(Topic: order.placed)] --> S1[Subscription: analytics<br/>fan-out semantics]
    T --> S2[Subscription: invoicing<br/>competing-consumer semantics]
    S1 --> A1[analytics-instance-1]
    S1 --> A2[analytics-instance-2]
    S2 --> I1[invoicing-instance-1]
    S2 --> I2[invoicing-instance-2]
    A1 -.->|both receive<br/>every Event| A2
    I1 -.->|exactly one instance<br/>receives each Event| I2
```

Every Subscription receives every matching Event (Fan-out across Subscriptions), but within one Subscription the instances compete — each Event goes to exactly one instance. This is the SNS-to-SQS shape, Kafka's consumer-group shape, and the shape any in-house broker eventually converges on. Conflating "Subscription" with "Subscriber instance" is the most common modelling error here, and it makes horizontal scaling of a Subscriber accidentally duplicate work.

## Model / Design

The interface a Publisher sees should mention the Topic and nothing else. The moment a `publish` signature accepts a Subscriber, a callback, or a channel-specific field, decoupling has been lost.

```mermaid
classDiagram
    class EventPublisher {
        <<interface>>
        +publish(String topic, Event event)
    }
    class SubscriptionRegistry {
        <<interface>>
        +register(Subscription s)
        +findMatching(String topic, Event e) List~Subscription~
    }
    class Broker {
        +publish(String topic, Event event)
        -dispatch(Subscription s, Event e)
    }
    class Subscription {
        +String id
        +String topicName
        +String subscriberId
        +String filterExpression
        +DeliveryMode mode
    }
    EventPublisher <|.. Broker
    Broker --> SubscriptionRegistry
    SubscriptionRegistry --> Subscription
```

`Broker` is the only component that knows both sides exist. That concentration is deliberate: it is the seam where Delivery, Acknowledgment, and Retry policy are enforced uniformly, instead of being reimplemented per Publisher.

## Code

```java
package com.handbook.events.pubsub;

public interface EventPublisher {
    void publish(String topicName, Event event);
}

public interface EventHandler {
    void handle(Event event);
}

public record Event(String id, String type, String aggregateId, String payload, Instant occurredAt) {}
```

An in-process broker that is nonetheless *topic-mediated* — the intermediate step most systems should start at, before adopting external infrastructure:

```java
package com.handbook.events.pubsub;

@Component
public class InProcessBroker implements EventPublisher {

    private final Map<String, List<Subscription>> subscriptionsByTopic = new ConcurrentHashMap<>();
    private final Map<String, EventHandler> handlersBySubscriber = new ConcurrentHashMap<>();
    private final ExecutorService dispatchPool;

    public InProcessBroker(ExecutorService dispatchPool) {
        this.dispatchPool = dispatchPool;
    }

    public void register(Subscription subscription, EventHandler handler) {
        handlersBySubscriber.put(subscription.subscriberId(), handler);
        subscriptionsByTopic
            .computeIfAbsent(subscription.topicName(), k -> new CopyOnWriteArrayList<>())
            .add(subscription);
    }

    @Override
    public void publish(String topicName, Event event) {
        for (Subscription sub : subscriptionsByTopic.getOrDefault(topicName, List.of())) {
            if (!sub.matches(event)) continue;
            // Async dispatch: a slow Subscriber must not become publish latency.
            dispatchPool.submit(() -> deliver(sub, event));
        }
    }

    private void deliver(Subscription sub, Event event) {
        try {
            handlersBySubscriber.get(sub.subscriberId()).handle(event);
        } catch (RuntimeException ex) {
            throw new DeliveryFailedException(sub.id(), event.id(), ex);
        }
    }
}
```

Note what this in-process broker still cannot do: survive a restart with undelivered Events, or apply a Retry budget across restarts. It is topic-mediated but not durable. Making it durable means persisting the Event before dispatch — which is the outbox shape from [Saga and Outbox for Reliable Publishing](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md).

The Subscription itself, with filtering:

```java
package com.handbook.events.pubsub;

public record Subscription(
        String id,
        String topicName,
        String subscriberId,
        String eventTypeFilter,   // null = accept all types on this Topic
        DeliveryMode mode) {

    public boolean matches(Event event) {
        return eventTypeFilter == null || eventTypeFilter.equals(event.type());
    }
}

public enum DeliveryMode { PUSH, PULL }
```

## Database

Durable Subscriptions are what distinguish this pattern from Observer, so they get a table:

```sql
CREATE TABLE topics (
    id          UUID PRIMARY KEY,
    name        TEXT NOT NULL UNIQUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE subscriptions (
    id                 UUID PRIMARY KEY,
    topic_id           UUID NOT NULL REFERENCES topics(id),
    subscriber_id      TEXT NOT NULL,
    event_type_filter  TEXT,
    delivery_mode      VARCHAR(16) NOT NULL,
    status             VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (topic_id, subscriber_id, event_type_filter)
);

CREATE INDEX idx_subscriptions_topic_active
    ON subscriptions(topic_id) WHERE status = 'ACTIVE';
```

The partial index is the hot path: every `publish` resolves active Subscriptions for a Topic. The `UNIQUE` constraint prevents the duplicate-Subscription bug that produces two Notifications per Event and is usually diagnosed only after users complain.

## Where not to use Pub-Sub

- **Single consumer, stable relationship.** A direct method call or an HTTP call is clearer. Routing a 1:1 interaction through a Topic adds a hop and an outage mode for no decoupling benefit.
- **When the Publisher needs the result.** Pub-Sub is fire-and-forget. Request/response over a Topic means correlating a reply Topic, timeouts, and cleanup — a worse RPC.
- **When a full broker is disproportionate.** A modular monolith with three in-process reactions does not need Kafka. Start with an in-process, topic-mediated broker; the `publish(topic, event)` call site does not change when it is later swapped for real infrastructure.
- **When strict global Ordering is required.** Topic-mediated Fan-out gives Ordering per partition key at best; global Ordering across a Topic means one partition and no parallelism ([Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md)).

## Tradeoffs

| Decision | Choose in-process broker | Choose external broker |
|---|---|---|
| Deployment | Single deployable unit | Multiple services consume the same Events |
| Durability need | Losing Events on restart is acceptable | Events must survive a crash |
| Ops budget | No new infrastructure | A broker to run, patch, monitor, capacity-plan |
| Replay | Not available | Retention window enables replay of past Events |
| Latency | Microseconds | Milliseconds, plus network variance |
| Backpressure signal | Thread-pool queue depth | Consumer lag, exposed and alertable |

## Interview Angle

- The precise distinction to state: Observer decouples what happens; Pub-Sub additionally decouples *who exists and when*. Temporal decoupling — the Subscriber can be offline — is the part candidates usually miss.
- Distinguish Fan-out across Subscriptions from competing consumers within one Subscription. Getting this wrong means a Subscriber that duplicates work as soon as it scales to two instances.
- Topic granularity is the design question worth volunteering. Per-event-type Topics silently discard per-aggregate Ordering.
- "Would you use Kafka here?" is often a trap. Naming an in-process, topic-mediated broker as the intermediate step — and the condition that would justify upgrading — is the stronger answer.

## Key Takeaways

- Pub-Sub replaces object references with a Topic name, adding temporal and spatial decoupling on top of Observer's behavioural decoupling.
- The intermediary is what makes durable Subscription, Acknowledgment, Retry, DLQ, and Backpressure expressible; they cannot be retrofitted onto a reference list.
- Prefer one Topic per aggregate stream with type headers plus Subscription-level filtering; it preserves per-aggregate Ordering.
- A Subscription is the unit of Fan-out; instances within a Subscription compete rather than each receiving a copy.
- Topic-mediated does not imply durable — an in-process broker is a legitimate midpoint, and the `publish(topic, event)` call site survives the eventual upgrade.
