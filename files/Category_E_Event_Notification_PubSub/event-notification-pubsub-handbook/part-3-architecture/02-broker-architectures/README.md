# Broker Architectures

> Who holds the Message between the Publisher and the Subscriber, and what does that choice cost?

**Depends on:** [Layered Architecture](../01-layered-architecture/README.md), [Channel Models](../../part-1-foundations/05-channel-models/README.md), [Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md), [Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Publisher](../../part-2-domain-model/05-publisher/README.md), [Subscriber and Consumer](../../part-2-domain-model/06-subscriber-and-consumer/README.md)
**Used by:** [Push vs Pull Delivery](../03-push-vs-pull-delivery/README.md), [Multi-Channel Routing](../06-multi-channel-routing/README.md), [Delivery Guarantees Deep Dive](../../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md)

## Core Idea

A broker is whatever holds a Message during the interval when the Publisher has finished and the Subscriber has not yet succeeded. That interval always exists; the only question is whether it lives in a variable, in a database, in Kafka, or inside Twilio's queue. Choosing a broker is choosing where durability, ordering, and Backpressure are enforced — and every choice moves those responsibilities somewhere, never eliminates them.

## Concept

### Three architectures, not two

The usual framing is "in-process vs external broker." That framing is incomplete for notification systems, because the final hop to a Recipient almost always crosses a **third-party channel gateway** — Twilio, SendGrid, FCM, APNs — which is itself a broker with its own queue, its own retry policy, and its own [Acknowledgment](../../part-1-foundations/06-delivery-guarantees/README.md) semantics that the system does not control.

```mermaid
flowchart TD
    subgraph T1["Tier 1 — In-process broker"]
      P1[Publisher] --> M1["Map&lt;Topic, List&lt;Subscriber&gt;&gt;<br/>+ executor"] --> S1[Subscriber]
    end
    subgraph T2["Tier 2 — External broker"]
      P2[Publisher] --> B2[("Kafka / RabbitMQ /<br/>SQS / SNS")] --> S2[Consumer]
    end
    subgraph T3["Tier 3 — Channel gateway"]
      S3[Delivery worker] --> G[("Twilio / SendGrid /<br/>FCM / APNs")] --> R[Recipient device]
    end
    T1 -.->|"same abstraction,<br/>different durability"| T2
    T2 -.-> T3
```

A production notification service usually contains all three: an in-process bus for intra-service domain Events, an external broker between routing and delivery workers, and a gateway for the last mile.

### Tier 1 — the in-process broker

The whole implementation is a map from Topic name to Subscriber list plus a dispatch mechanism. This is the seed pub-sub library and the Observer pattern in operational clothing ([Observer Pattern](../../part-5-design-patterns/01-observer-pattern/README.md), [Publish-Subscribe Pattern](../../part-5-design-patterns/02-publish-subscribe-pattern/README.md)).

Its virtues are real: nanosecond dispatch, no serialization, no infrastructure, trivially debuggable stack traces. Its limits are structural, not fixable by better code:

- **Durability is zero.** Process death loses every undelivered Message. There is no at-least-once guarantee available, because the only copy of the Message is in heap.
- **Subscribers must be in the same process.** Fan-out cannot cross a network boundary.
- **Backpressure is either blocking or dropping.** A bounded queue plus a caller-runs policy pushes backpressure into the Publisher's thread; an unbounded queue converts a slow Subscriber into an `OutOfMemoryError`. There is no third option.
- **Failure isolation must be hand-built.** One Subscriber throwing must not abort the loop, and one slow Subscriber must not block the others — which means an executor per Subscriber group, which means the in-process broker starts growing the same knobs an external broker already has.

The honest rule: an in-process broker is correct when losing a Message on crash is *acceptable*. Logging frameworks and cache-invalidation notifications qualify. Payment receipts do not.

### Tier 2 — the external broker

An external broker adds a durable, out-of-process log or queue between Publisher and Consumer. The four common shapes differ in ways that matter more than their feature lists:

| Broker | Storage model | Fan-out model | Ordering scope | Redelivery mechanism |
|---|---|---|---|---|
| Kafka | Retained, replayable partitioned log | Many consumer groups read the same log independently | Per partition | Consumer re-reads from a committed offset |
| RabbitMQ | Transient queues, destructive read | Exchange copies a Message into N queues | Per queue, single consumer | Unacked Message requeued on channel close |
| SQS | Durable queue, destructive read after ack | One queue = one logical consumer | None (FIFO queues: per message-group) | Visibility timeout expiry |
| SNS | No storage; fan-out router | Push to N subscribed endpoints/queues | None | Retry policy per subscription |

The consequential differences:

- **Retained log vs destructive read.** Kafka lets a new Subscriber replay history and lets a buggy Consumer be fixed and re-run over the same Events. A queue that deletes on ack cannot do this — once acked, the Message is gone, and recovery means re-publishing from the source of truth. For notification systems this decides whether "we shipped a bug, resend the last hour" is a config change or an incident.
- **Where fan-out happens.** Kafka fans out by *readers* (each consumer group has its own offset over one copy of the data). RabbitMQ and SNS fan out by *copies* (N queues, N messages). Copy-based fan-out multiplies storage and makes per-Subscriber failure independent; reader-based fan-out keeps one copy and makes a slow reader visible as offset lag.
- **Ordering is always narrower than the Topic.** No broker orders an entire Topic at scale; they order a partition or a message group. This is why the [partition key](../../part-4-distributed-systems/04-ordering-guarantees/README.md) is a domain decision, not an infrastructure one.
- **SNS + SQS is the canonical composition.** SNS gives topic-based fan-out; SQS gives per-Subscriber durability and independent retry. Using SNS alone means each endpoint's failure is SNS's problem, with a retry policy far weaker than a queue plus a DLQ.

Mechanics of these brokers are examined in [Kafka, SQS, and Redis Pub-Sub Mechanics](../../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md); here they matter only as an architectural choice.

### Tier 3 — the third-party channel gateway

A gateway is a broker with an API instead of a protocol, and with three properties that reshape the design around it:

1. **Its Acknowledgment is not delivery.** `202 Accepted` from SendGrid means the gateway queued the Message. Actual delivery, bounce, or block arrives later on a webhook. The [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md) therefore has two terminal-ish states — *accepted by gateway* and *delivered to Recipient* — and conflating them makes the delivery ledger lie.
2. **It rate-limits, and its limits are the system's limits.** A gateway quota is a hard ceiling that must be modelled locally as a concurrency and rate budget ([Rate Limiting and Throttling](../08-rate-limiting-and-throttling/README.md)), otherwise the system discovers it by getting `429`s at peak.
3. **It fails as a unit.** When a provider degrades, every Delivery on that Channel degrades simultaneously. This is exactly the failure a [Circuit Breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) exists for, and the reason [Multi-Channel Routing](../06-multi-channel-routing/README.md) needs fallback chains.

Because gateways differ per Channel but the system must treat them uniformly, each is wrapped in a `ChannelSender` adapter — the [Strategy](../../part-5-design-patterns/04-strategy-pattern/README.md) plus [Factory](../../part-5-design-patterns/05-factory-pattern/README.md) pairing.

## Model / Design

### The broker abstraction the application should see

The application code should not know which tier is underneath. One interface, three implementations, chosen by configuration:

```java
package com.handbook.events.broker;

public interface MessageBroker {
    /** Durably (or not, per implementation) hand the Message to the Topic. */
    PublishReceipt publish(String topic, EventEnvelope envelope);

    /** Register a durable Subscription; returns a handle for unsubscribing. */
    SubscriptionHandle subscribe(String topic, String subscriptionName, MessageHandler handler);
}

public interface MessageHandler {
    /** Must be idempotent: at-least-once brokers will redeliver. */
    void onMessage(EventEnvelope envelope, AckContext ack);
}
```

The `AckContext` parameter is the important design detail. An in-process broker can pass a no-op ack; Kafka passes offset commit; SQS passes a receipt handle. Exposing ack as an explicit object rather than "return normally = success" makes it possible to defer an Acknowledgment until an asynchronous gateway webhook arrives — which Tier 3 requires.

```java
public interface AckContext {
    void ack();
    void nack(Duration retryAfter);
    void deadLetter(String reason);
}
```

### Choosing a tier

```mermaid
flowchart TD
    A{"Must the Message survive<br/>a process restart?"} -->|No| B{"Subscribers in the<br/>same process?"}
    B -->|Yes| INPROC["In-process broker<br/>(bounded queue + executor)"]
    B -->|No| EXT
    A -->|Yes| C{"Do Subscribers need to<br/>replay history?"}
    C -->|Yes| KAFKA["Retained log<br/>(Kafka / Pulsar)"]
    C -->|No| D{"Independent per-Subscriber<br/>retry and DLQ needed?"}
    D -->|Yes| SNSQ["Fan-out router + queue per Subscriber<br/>(SNS+SQS / RabbitMQ exchange+queues)"]
    D -->|No| EXT["Single durable queue<br/>(SQS / RabbitMQ)"]
    KAFKA --> GW
    SNSQ --> GW
    EXT --> GW
    INPROC --> GW{"Does the last hop leave<br/>the organisation?"}
    GW -->|Yes| GATE["Channel gateway adapter<br/>+ circuit breaker + async status webhook"]
```

### Database as broker

A `delivery_attempts` table polled by workers is a legitimate broker, and for most notification systems it is the right first choice. It gives durability, exact visibility into every pending Message with plain SQL, transactional coupling to domain writes, and a trivially inspectable DLQ.

```sql
-- Claim work atomically; SKIP LOCKED is what makes a table a real queue.
UPDATE delivery_attempts
   SET status = 'IN_FLIGHT', attempt_no = attempt_no + 1, claimed_at = now()
 WHERE id IN (
     SELECT id FROM delivery_attempts
      WHERE status IN ('PENDING','FAILED')
        AND channel = :channel
        AND next_attempt_at <= now()
      ORDER BY priority DESC, next_attempt_at
      FOR UPDATE SKIP LOCKED
      LIMIT :batch
 )
RETURNING *;
```

Its ceiling is real: polling latency, index bloat from high-churn status columns, and contention past roughly a few thousand claims per second. It is a ceiling worth hitting before migrating, because the migration is a transport change, not an architecture change — the layers of [Chapter 1](../01-layered-architecture/README.md) are unaffected.

## Tradeoffs

| Dimension | In-process | External broker | Channel gateway |
|---|---|---|---|
| Durability | None | Configurable, up to quorum-replicated | Provider's, opaque |
| Latency | Nanoseconds | 1-50 ms | 100 ms - seconds |
| Delivery Guarantee achievable | At-most-once | At-least-once (exactly-once with Idempotency) | At-least-once, with delayed status |
| Ordering | Insertion order, single-threaded only | Per partition / message group | None |
| Backpressure signal | Blocked caller or dropped Message | Queue depth / consumer lag | `429` responses |
| Operational cost | Zero | Cluster ownership or managed-service bill | Per-Message price |
| Failure isolation | Manual | Per queue or consumer group | Per provider (all-or-nothing) |
| Debuggability | Stack trace | Offset/queue inspection | Provider dashboard only |

Positions worth defending: use an in-process broker *only* where loss is acceptable; prefer a database-backed queue over a broker until throughput or multi-consumer replay demands otherwise; never treat a gateway `202` as a Delivery; and always place a durable queue between the system and any gateway so provider downtime becomes queue depth rather than lost Notifications.

## Interview Angle

- "Kafka or RabbitMQ?" is a trap unless the candidate first asks whether Subscribers need replay and whether fan-out is by reader or by copy. Those two questions decide it; feature lists do not.
- Candidates rarely mention the third tier. Saying "the SMS gateway is itself a broker whose ack is not a delivery, so I need an async status webhook and a two-phase Delivery state" is a distinguishing answer.
- Expect "why not just call the provider directly from the API handler?" The answer is availability coupling: the system's uptime becomes the product of every provider's uptime.
- A common wrong answer is unbounded in-process queues for "performance." The correct framing is that an unbounded queue does not remove Backpressure, it converts it into memory exhaustion — see [Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md).

## Key Takeaways

- A broker is wherever the Message waits; the choice is about where durability, ordering, and Backpressure are enforced, not whether they exist.
- Three tiers coexist in real systems: in-process bus, external broker, third-party channel gateway.
- Retained-log brokers enable replay and fan-out by reader; destructive-read queues give per-Subscriber isolation and independent DLQs.
- A gateway `202` is acceptance, not Delivery — model the two states separately or the delivery ledger becomes untrustworthy.
- `SELECT ... FOR UPDATE SKIP LOCKED` turns a PostgreSQL table into a competent queue, and that is the correct starting point for most notification systems.
