# Classification Framework

> Five independent axes that, once fixed, determine almost every other decision in an event-driven design.

**Depends on:** [Understanding Event-Driven and Notification Systems](../01-understanding-event-driven-and-notification-systems/README.md), [Universal Event Lifecycle](../02-universal-event-lifecycle/README.md)
**Used by:** [Channel Models](../05-channel-models/README.md), [Delivery Guarantees](../06-delivery-guarantees/README.md), [Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md)

## Core Idea

Messaging systems are not points on a single spectrum from "simple" to "Kafka." They are points in a five-dimensional space: **push vs pull**, **synchronous vs asynchronous**, **fan-out vs point-to-point**, **in-process vs distributed broker**, and **transient vs durable**. Each axis is independently selectable, and each choice forces specific downstream mechanisms.

The practical value of the framework is diagnostic. Given a vague requirement ("we need notifications"), fixing the five coordinates converts it into a concrete design. Given an existing system that misbehaves, locating it on the axes usually explains why — most production pathologies are the result of a system built on one set of coordinates being used as if it had different ones.

## Concept

### Axis 1 — Push vs pull

*Who initiates the Delivery Attempt?*

In **push**, the broker (or dispatcher) calls the Subscriber: a webhook HTTP POST, an SNS-to-Lambda invocation, a WebSocket frame, an in-process listener invocation. In **pull**, the Subscriber asks for work: Kafka `poll()`, SQS `ReceiveMessage`, a worker `SELECT ... FOR UPDATE SKIP LOCKED` over an outbox table.

The consequence chain is what matters:

| | Push | Pull |
|---|---|---|
| Latency | Lowest possible — Delivery starts the moment routing completes | Bounded below by poll interval (or long-poll wake-up) |
| Backpressure | Must be added explicitly (rate limits, concurrency caps, circuit breakers) | Intrinsic — a Subscriber that stops polling stops receiving |
| Subscriber addressability | Broker must reach the Subscriber; requires a public endpoint or an open connection | Subscriber reaches out; works behind NAT and firewalls |
| Failure attribution | Broker sees the failure and owns retry | Subscriber sees the failure and owns retry (broker only sees a missing ack) |
| Fairness across Subscribers | Broker controls dispatch order and can starve or prioritize | Each Subscriber self-paces; a slow one falls behind alone |

Push is the right default when latency dominates and Subscribers are few and controlled. Pull is the right default when Subscribers are heterogeneous in speed, numerous, or outside the network boundary. A large fraction of real systems are hybrid: durable pull between services, push on the last hop to a device or browser.

### Axis 2 — Synchronous vs asynchronous

*Does the Publisher's thread wait for the Delivery outcome?*

This is orthogonal to push/pull and is frequently confused with it. A synchronous in-process Observer call is push and synchronous. A webhook dispatched by a background worker is push and asynchronous. A blocking `poll()` in a request thread is pull and synchronous.

The decisive question is whether the Publisher's failure is coupled to the Subscriber's failure. Synchronous publication means a Subscriber exception can fail the Publisher's transaction — which is *sometimes exactly what is wanted* (a validation hook, an authorization check) and usually not.

```mermaid
flowchart TD
    A[Publisher calls publish] --> B{Synchronous?}
    B -->|Yes| C[Subscriber runs on publisher thread]
    C --> D[Subscriber exception propagates<br/>publisher transaction can roll back]
    C --> E[Publisher latency = sum of subscriber latencies]
    B -->|No| F[Message buffered / persisted]
    F --> G[Publisher returns immediately]
    G --> H[Subscriber failure invisible to publisher<br/>needs retry + DLQ + observability]
```

The seed logging framework illustrates the trap well. A logger whose handlers write synchronously to a file and a network socket makes every `log()` call as slow as the slowest handler, and a network hiccup in the log shipper stalls request-handling threads. Making the handler chain asynchronous behind a bounded queue fixes latency coupling and immediately raises the question this framework's fifth axis answers: what happens when the queue is full?

### Axis 3 — Fan-out vs point-to-point

*How many Subscribers receive a given Event?*

**Point-to-point** (queue semantics): the Message is delivered to exactly one member of a consumer set. Used for work distribution — "some worker must send this email." Adding workers increases throughput.

**Fan-out** (topic semantics): the Message is delivered to *every* Subscription on the Topic. Used for notification of a fact — "six independent systems must learn the order was paid." Adding Subscriptions increases total work linearly.

```mermaid
flowchart LR
    subgraph "Point-to-point (one delivery)"
    P1[Publisher] --> Q[Queue]
    Q --> W1[Worker 1]
    Q -.->|not delivered| W2[Worker 2]
    Q -.->|not delivered| W3[Worker 3]
    end
    subgraph "Fan-out (N deliveries)"
    P2[Publisher] --> T[Topic]
    T --> S1[Subscription A]
    T --> S2[Subscription B]
    T --> S3[Subscription C]
    end
```

Real brokers compose both: a Kafka topic fans out to consumer *groups*, and within a group Messages are point-to-point across group members. AWS's SNS→SQS pattern is explicitly a fan-out layer feeding point-to-point queues. This composition — fan-out for independence, point-to-point for scaling within a Subscriber — is the standard shape and worth recognizing as one pattern rather than two technologies.

The scaling consequence is severe and often discovered late. Fan-out amplification means one publish becomes N Deliveries; a chat message to a 100,000-member channel is 100,000 Delivery Attempts. Whether that is computed at write time or read time is the central question of [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md).

### Axis 4 — In-process vs distributed broker

*Does the Message cross a process boundary?*

An in-process bus is a data structure: a map from Topic to a list of Subscribers, plus optional thread-pool dispatch. It has zero network cost, zero serialization cost, zero operational surface — and zero durability. Process death loses everything in flight.

A distributed broker is a separate system with its own replication, retention, and failure modes. It buys temporal decoupling across process restarts, cross-service and cross-language consumption, and horizontal scale, at the cost of serialization, network latency, and operating a stateful cluster.

| | In-process | Distributed broker |
|---|---|---|
| Delivery latency | Microseconds | Milliseconds (single-digit to tens) |
| Survives publisher restart | No | Yes |
| Cross-service consumption | No | Yes |
| Serialization required | No — pass object references | Yes — schema and versioning become concerns |
| Ops burden | None | Cluster, retention, partitions, monitoring, upgrades |
| Debuggability | Stack traces work | Requires distributed tracing |

The failure mode to avoid is the middle: an in-process bus load-bearing for a business-critical fact. Decoupling modules inside one deployable is a legitimate and excellent use of an in-process bus; guaranteeing that a payment receipt is eventually sent is not.

### Axis 5 — Transient vs durable

*Is the Message persisted before Acknowledgment?*

Transient means the Message lives only in memory and only for as long as delivery is being attempted. Durable means it is written to disk (or replicated) at Publication and retained until acknowledged or expired.

This axis alone determines whether the lifecycle's `PENDING` state can survive a restart, and therefore whether retry and DLQ are even implementable. A transient system cannot have a meaningful Dead Letter Queue: if the process dies, the queue dies with it.

Durability has gradations that matter in practice:

- **In-memory only** — Redis Pub/Sub, an in-process bus. If no Subscriber is connected at publish time, the Event never existed.
- **Persisted, delete-on-ack** — SQS, RabbitMQ with durable queues. The Message exists until consumed, then is gone. Replay is impossible.
- **Persisted log with retention** — Kafka. The Message exists for a retention window regardless of consumption; Subscribers hold offsets, so replay and late-joining Subscribers are both possible.

The third mode is qualitatively different and often the deciding factor. "Can a new Subscriber added tomorrow process last week's Events?" is answerable only with a retained log.

### Composing the axes: the same requirement, four coordinates

```mermaid
flowchart TD
    R[Requirement: notify systems<br/>that an order was paid] --> A1{Latency < 10ms<br/>and same process?}
    A1 -->|Yes| C1[In-process, push, sync, fan-out, transient<br/>= Observer bus]
    A1 -->|No| A2{Must survive<br/>consumer downtime?}
    A2 -->|No| C2[Redis Pub/Sub<br/>push, async, fan-out, transient]
    A2 -->|Yes| A3{Need replay or<br/>late subscribers?}
    A3 -->|No| C3[SNS to SQS<br/>pull, async, fan-out then P2P, durable delete-on-ack]
    A3 -->|Yes| C4[Kafka<br/>pull, async, fan-out by group, durable retained log]
```

Every leaf is a legitimate answer to "notify systems that an order was paid." Which one is correct depends entirely on the three questions in the branches, which is why "which broker should we use" is unanswerable before the axes are fixed.

## Model / Design

Classifying the four seed systems against all five axes shows how much design content the framework captures:

| System | Push/pull | Sync/async | Fan-out/P2P | In-process/broker | Transient/durable |
|---|---|---|---|---|---|
| Logging framework (basic) | Push | Sync | Fan-out (to appenders) | In-process | Transient |
| Logging framework (async, shipped) | Push | Async | Fan-out | In-process → broker on the ship hop | Bounded buffer, then durable |
| In-process pub-sub library | Push | Configurable | Fan-out | In-process | Transient |
| Waitlist / back-in-stock notifier | Pull (worker drains) | Async | P2P per Recipient, fan-out per item event | Broker | Durable (the waitlist *is* the store) |
| Multi-channel notification service | Pull internally, push on the provider hop | Async | Fan-out to Channels per Recipient | Broker | Durable |
| Distributed event bus (Kafka-style) | Pull | Async | Fan-out by consumer group | Broker | Durable retained log |

Two observations from this table generalize:

The logging framework changes coordinates on two axes the moment logs must reach a central aggregator, and that single change introduces every hard problem in the book — buffering, loss under overload, ordering across threads, backpressure. "Add async logging" is not a small change; it is a move to different coordinates.

The waitlist notifier is durable *without a broker*, because its Postgres waitlist table plays the broker's role. Recognizing that a database table with a claim query is a legitimate durable queue — the pattern behind every outbox implementation — prevents unnecessary infrastructure.

## Code

The axes are visible in the type signature of the publish operation. A transient synchronous fan-out bus can return `void` because there is nothing meaningful to report:

```java
package com.handbook.events.bus;

/** In-process, push, synchronous, fan-out, transient. */
public interface InProcessEventBus {
    <E> void publish(String topic, E event);          // no receipt: nothing durable happened
    <E> AutoCloseable subscribe(String topic, java.util.function.Consumer<E> handler);
}
```

A durable asynchronous publisher cannot: the caller needs proof the Message was persisted, and that proof is what makes retry and audit possible.

```java
package com.handbook.events.publish;

import java.util.concurrent.CompletableFuture;

/** Brokered, async, durable. */
public interface DurableEventPublisher {
    CompletableFuture<PublishReceipt> publish(EventEnvelope envelope);
}

public record PublishReceipt(
    java.util.UUID eventId,
    String topic,
    long offset,               // position in the durable log, when the broker exposes one
    java.time.Instant persistedAt
) {}
```

The difference in return type is not cosmetic. Code written against `void publish` cannot be retrofitted to give at-least-once guarantees, because callers were never given anything to correlate, log, or retry against. Choosing coordinates on the durability axis is choosing an API shape.

## Tradeoffs

| Axis | Choose the left when | Choose the right when | Hidden cost of the right |
|---|---|---|---|
| Push / pull | Latency is user-visible; Subscribers are few and reachable | Subscribers vary in speed or live outside the network | Poll overhead and latency floor |
| Sync / async | The Publisher's correctness depends on the Subscriber | The Publisher only records a fact | Lost stack traces; needs retry, DLQ, tracing |
| Fan-out / P2P | Multiple independent systems need the same fact | Work must be distributed across identical workers | Fan-out amplification: 1 publish → N deliveries |
| In-process / broker | Modules inside one deployable | Facts must survive restarts or cross services | Serialization, schema versioning, cluster ops |
| Transient / durable | Loss is acceptable (metrics samples, presence pings) | Loss is a defect (payments, receipts, audit) | Storage, retention policy, replay tooling, ordering constraints |

The single most expensive mistake on these axes is choosing transient for a fact whose loss is a defect. It is cheap to build, invisible in testing, and produces the exact production incident — "the customer never got the confirmation" — that is impossible to reconstruct afterwards, because the evidence was never persisted.

## Interview Angle

- Asking which broker to use before the five axes are fixed is a scoping failure. Stating the axes explicitly ("push on the last hop, pull internally, durable with 7-day retention, fan-out to three consumer groups") demonstrates a model.
- Interviewers probe axis independence deliberately: "you said asynchronous — does that mean pull?" It does not, and saying so cleanly is high signal.
- The strongest use of this framework mid-interview is to force a requirement to be stated: "must a Subscriber added next month see today's Events?" answers the durability axis and eliminates half the technology options in one question.
- A common wrong answer is treating Kafka as strictly better than SQS. They occupy different coordinates on the durability axis (retained log vs delete-on-ack) and the fan-out axis. If replay is not needed, the retained log is unused complexity.

## Key Takeaways

- Five independent axes classify every event-driven system: push/pull, sync/async, fan-out/point-to-point, in-process/broker, transient/durable.
- The axes are orthogonal. Asynchronous does not imply pull; push does not imply transient. Conflating them is the most common vocabulary error in design discussions.
- Durability governs whether retry, DLQ, and replay are implementable at all — it is the axis with the largest downstream consequences.
- Real systems compose fan-out and point-to-point (SNS→SQS, Kafka topic→consumer group); recognize this as one pattern, not two products.
- A database table with a claim query is a legitimate durable queue; not every durability requirement needs a broker.
- Next: [Event Models](../04-event-models/README.md) fixes the first link in the chain — what shape the Event itself takes.
