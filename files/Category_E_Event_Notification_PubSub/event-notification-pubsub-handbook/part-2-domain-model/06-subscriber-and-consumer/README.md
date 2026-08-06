# Subscriber and Consumer

> Two roles the literature blurs: a Subscriber declares interest and owns the Subscription; a Consumer is a running process that pulls and processes Messages, usually one of several in a group.

**Depends on:** [Subscription](../04-subscription/README.md), [Topic and Channel](../03-topic-and-channel/README.md), [Publisher](../05-publisher/README.md)
**Used by:** [Delivery Attempt](../07-delivery-attempt/README.md), [Part III — Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md), [Part IV — Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)

## Core Idea

A **Subscriber** is a logical identity — a service, an application, a team — that holds [Subscriptions](../04-subscription/README.md) and is the addressable target of Delivery. A **Consumer** is a physical process or thread that actually receives and processes Messages on behalf of a Subscriber. One Subscriber typically has many Consumers, and the number changes with load while the Subscription stays fixed. Getting this split right is what makes horizontal scaling a deployment concern instead of a data-model change.

## Concept

### Logical identity versus physical worker

```mermaid
flowchart TD
    T["Topic: commerce.order<br/>4 partitions"]
    T --> S["Subscription<br/>subscriber = fulfilment-service"]
    S --> CG["Consumer Group: fulfilment-service"]
    CG --> C1["Consumer 1<br/>pod-a, partitions 0,1"]
    CG --> C2["Consumer 2<br/>pod-b, partition 2"]
    CG --> C3["Consumer 3<br/>pod-c, partition 3"]
```

Scaling from three pods to six changes nothing in the Subscription — it changes only the partition-to-Consumer assignment. That is the whole point of the separation. If Consumers were modelled as the subscribing entity, every deploy would create and destroy Subscriptions, cursors would be orphaned, and Events would be duplicated or skipped during rollouts.

The same distinction, restated as a table:

| | Subscriber | Consumer |
|---|---|---|
| Nature | Logical identity | Running process / thread |
| Lifetime | Months to years | Minutes to days |
| Count | One per interested party | Elastic, changes with load |
| Persisted? | Yes — a row | Usually ephemeral (a lease/heartbeat row at most) |
| Owns | Subscription, filter, endpoint | Partition assignment, in-flight Messages, offsets it commits |
| Identified by | `subscriberId` (stable UUID) | `consumerId` (instance id, regenerated on restart) |

### Consumer groups and the competing-consumers pattern

Within one Subscription, Consumers *compete*: each Message goes to exactly one member of the group. Across Subscriptions, Events are *fanned out*: every Subscription receives every matching Event. Both behaviours coexist on the same Topic, and confusing them is the most common source of "why did every pod send the same email?"

```mermaid
flowchart LR
    E[Event] --> T[Topic]
    T -->|fan-out| SA["Subscription A<br/>(fulfilment)"]
    T -->|fan-out| SB["Subscription B<br/>(analytics)"]
    SA -->|"competing: exactly one"| A1[Consumer a1]
    SA -->|" "| A2[Consumer a2]
    SB -->|"competing: exactly one"| B1[Consumer b1]
```

The rule: **Fan-out happens at the Subscription level; competition happens within a Subscription's consumer group.** A team that wants each pod to see every Event has asked for *N* Subscriptions, not one — and that is almost always a mistake worth challenging, because it means the work is not idempotent-safe under scaling.

Partition assignment across a group is what makes competing consumption compatible with Ordering: each partition is assigned to exactly one Consumer at a time, so per-key order is preserved even while the group processes in parallel. Rebalancing — the reassignment that happens when a Consumer joins or dies — is therefore a correctness-sensitive operation, not just an availability one, and is covered in [Part IV](../../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md).

### The Subscriber's contract

A Subscriber must satisfy four obligations. These are the terms on which the rest of the system's guarantees rest.

1. **Be reachable at a declared endpoint** (for push) or **poll** (for pull). The endpoint is a Subscriber property, not a Subscription property, because one service has one address regardless of how many Topics it subscribes to.
2. **Acknowledge only after durable processing.** Acknowledging on receipt and then processing converts at-least-once into at-most-once and silently loses Events on crash. This single mistake accounts for a large share of "the broker lost my message" reports.
3. **Be idempotent.** At-least-once delivery means duplicates are guaranteed, not hypothetical. A Consumer that is not idempotent is not correct, and no broker configuration fixes it. Mechanics in [Part IV](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md).
4. **Fail fast and visibly on poison Messages.** A Message that will never succeed must be rejected so it can reach the [Dead Letter](../11-dead-letter/README.md) store, not retried forever. Swallowing the exception and acknowledging is worse than either.

### Handler shape: one Message or a batch?

| | Per-Message handler | Batch handler |
|---|---|---|
| Signature | `handle(Message m)` | `handle(List<Message> batch)` |
| Ack granularity | Precise — one failure isolates one Message | Coarse — one failure taints the batch unless partial ack is supported |
| Throughput | Lower (per-Message overhead) | Much higher (bulk DB writes, one round trip) |
| Idempotency complexity | Simple | Harder — partial application must be safe |
| Fits | Webhook delivery, notification sends | Analytics sinks, log ingestion, metric rollups |

Batching is the single largest throughput lever available on the consuming side, and the reason to reach for it is the *downstream* write, not the broker read: inserting 500 rows in one statement is roughly two orders of magnitude cheaper than 500 statements. The cost is that error handling stops being per-Message. The workable compromise is batch-process, then per-Message ack for the successes and per-Message retry for the failures — which requires per-message acknowledgment rather than cursor-based progress, per [Subscription](../04-subscription/README.md).

### Backpressure, briefly

When Publishers outpace Consumers, something must give. The Consumer's levers are visible in the domain model:

- **`maxInFlight` on the Subscription** — the ceiling on unacknowledged Messages. Lowering it is the cheapest and most direct throttle, because a full in-flight window naturally stops the Consumer from fetching more.
- **Prefetch / poll batch size** — how much a Consumer pulls per round trip.
- **Consumer count** — horizontal capacity, capped by partition count.
- **Lag** — the observable symptom: `highWatermark - committedOffset` per partition. This is the number to alarm on, and the only one that distinguishes "slow" from "stopped."

Pull-based Consumers get Backpressure for free: they simply fetch less. Push-based Subscribers must signal it explicitly — HTTP 429, or a slow response that the dispatcher interprets as a reason to reduce concurrency. This asymmetry is one of the strongest arguments for pull delivery at high volume, developed in [Part III](../../part-3-architecture/03-push-vs-pull-delivery/README.md) and [Part IV](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md).

### Common mistakes

| Mistake | Consequence |
|---|---|
| Acknowledging before processing | At-least-once silently degrades to at-most-once; Events lost on crash |
| Modelling each pod as a Subscriber | Subscription churn on every deploy; duplicate Fan-out |
| Non-idempotent handler | Duplicate side effects (double charge, double email) on every retry |
| Catch-all `catch (Exception e) { ack(); }` | Poison Messages vanish silently; no DLQ, no alert |
| Unbounded handler concurrency | Consumer exhausts its own DB pool and stalls, taking the whole group's throughput with it |
| Blocking I/O inside a handler with no timeout | One hung provider call pins a partition indefinitely; lag grows without any error |
| More Consumers than partitions | Extra Consumers idle; scaling appears to do nothing |

The last two are the ones that produce silent stalls, which are far harder to diagnose than crashes. Every handler needs a timeout, and every Consumer needs a lag metric.

## Model / Design

```mermaid
classDiagram
    class Subscriber {
        +UUID id
        +String name
        +SubscriberType type
        +String endpointUrl
        +String authSecretRef
        +boolean active
    }
    class ConsumerInstance {
        +String consumerId
        +UUID subscriberId
        +Set~Integer~ assignedPartitions
        +Instant lastHeartbeatAt
        +int inFlightCount
    }
    class MessageHandler {
        <<interface>>
        +handle(Message message) HandlerResult
    }
    class HandlerResult {
        <<enumeration>>
        ACK
        RETRY
        REJECT
    }
    Subscriber "1" --> "many" Subscription
    Subscriber "1" --> "many" ConsumerInstance
    ConsumerInstance --> MessageHandler
    MessageHandler --> HandlerResult
```

### Fields

| Entity | Field | Notes |
|---|---|---|
| `Subscriber` | `id` | Stable across restarts and deploys — the anchor for Subscriptions |
| | `name` | Service name, unique; used in metrics and consumer group naming |
| | `type` | `SERVICE`, `WEBHOOK`, `IN_PROCESS`, `HUMAN_RELAY` |
| | `endpointUrl` | Push target; null for pull Subscribers |
| | `authSecretRef` | Reference to a secret store key — never the secret itself |
| | `active` | Global kill switch across all this Subscriber's Subscriptions |
| `ConsumerInstance` | `consumerId` | Regenerated per process start |
| | `assignedPartitions` | Current assignment; changes on rebalance |
| | `lastHeartbeatAt` | Liveness; a stale heartbeat triggers reassignment |
| | `inFlightCount` | Observable Backpressure signal |

`HandlerResult` as a three-valued enum rather than a boolean or a thrown exception is the important design choice. `ACK` means processed. `RETRY` means transient failure, try again per the retry policy. `REJECT` means this Message will never succeed — go straight to the DLQ without burning the retry budget. Systems that only distinguish success from failure retry poison Messages the maximum number of times before dead-lettering them, wasting capacity and delaying every other Message behind them.

## Code

```java
package com.handbook.events.consume;

public interface MessageHandler {
    HandlerResult handle(Message message);
}

public enum HandlerResult { ACK, RETRY, REJECT }
```

```java
@Component
public class OrderFulfilmentHandler implements MessageHandler {

    private final FulfilmentService fulfilment;
    private final ProcessedEventRepository processed;

    public OrderFulfilmentHandler(FulfilmentService fulfilment, ProcessedEventRepository processed) {
        this.fulfilment = fulfilment;
        this.processed = processed;
    }

    @Override
    @Transactional
    public HandlerResult handle(Message message) {
        // Deduplication: the Event id is the idempotency key (see Ch. 2).
        if (!processed.tryClaim(message.eventId(), subscriptionId)) {
            return HandlerResult.ACK;   // already handled; ack without re-applying
        }
        try {
            var payload = message.payloadAs(OrderPlaced.class);
            fulfilment.reserveStock(payload.orderId(), payload.items());
            return HandlerResult.ACK;
        } catch (SchemaMismatchException | ValidationException e) {
            return HandlerResult.REJECT;   // will never succeed — straight to DLQ
        } catch (TransientDownstreamException e) {
            return HandlerResult.RETRY;
        }
    }
}
```

Three things are load-bearing. `tryClaim` inserts into a per-Subscription processed-Event table and returns false on unique-constraint conflict, making the handler safe under duplicate delivery. The claim and the business write share one transaction, so a rollback un-claims the Event. And the exception taxonomy maps directly onto `REJECT` versus `RETRY` — a distinction impossible to make from a bare `catch (Exception e)`.

```java
public class PollingConsumer implements Runnable {

    private final Subscription subscription;
    private final MessageHandler handler;
    private final MessageBroker broker;
    private final Semaphore inFlight;   // sized from subscription.maxInFlight()

    @Override
    public void run() {
        while (running) {
            int capacity = inFlight.availablePermits();
            if (capacity == 0) {
                sleepBriefly();          // Backpressure: stop fetching, do not spin
                continue;
            }
            List<Message> batch = broker.poll(subscription.id(), Math.min(capacity, 100));
            for (Message m : batch) {
                inFlight.acquireUninterruptibly();
                executor.submit(() -> {
                    try {
                        dispatch(m, handler.handle(m));
                    } finally {
                        inFlight.release();
                    }
                });
            }
        }
    }
}
```

The poll size is derived from remaining in-flight capacity rather than being a fixed constant. That one line is what turns `maxInFlight` from documentation into an actual Backpressure mechanism: a Consumer whose handlers are slow stops asking for work, the broker's backlog grows visibly as lag, and nothing is dropped or buffered without bound.

## Database

```sql
CREATE TABLE subscribers (
    id              UUID PRIMARY KEY,
    name            VARCHAR(255) NOT NULL UNIQUE,
    type            VARCHAR(32)  NOT NULL
                        CHECK (type IN ('SERVICE','WEBHOOK','IN_PROCESS','HUMAN_RELAY')),
    endpoint_url    TEXT,
    auth_secret_ref VARCHAR(255),
    active          BOOLEAN NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT push_requires_endpoint
        CHECK (type <> 'WEBHOOK' OR endpoint_url IS NOT NULL)
);

-- Consumer liveness and partition assignment. Short-lived rows, heavily updated.
CREATE TABLE consumer_instances (
    consumer_id        VARCHAR(128) PRIMARY KEY,
    subscriber_id      UUID NOT NULL REFERENCES subscribers(id),
    subscription_id    UUID NOT NULL REFERENCES subscriptions(id),
    assigned_partitions INT[] NOT NULL DEFAULT '{}',
    in_flight_count    INT NOT NULL DEFAULT 0,
    last_heartbeat_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_consumer_heartbeat ON consumer_instances (last_heartbeat_at);

-- Deduplication ledger: one row per (Event, Subscription) successfully claimed.
CREATE TABLE processed_events (
    subscription_id UUID NOT NULL,
    event_id        UUID NOT NULL,
    processed_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (subscription_id, event_id)
);
```

`auth_secret_ref` stores a pointer into a secret manager, never a credential. A `subscribers` table containing webhook signing secrets in plaintext is a breach waiting for a backup to leak.

The `processed_events` primary key is `(subscription_id, event_id)`, not `event_id` alone — the same Event legitimately reaches many Subscriptions, and each must be able to claim it independently. This table grows without bound and needs a retention policy tied to the maximum possible redelivery window, typically the Topic's retention; older rows can no longer be redelivered and are safe to drop.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Subscriber granularity | One per service | One per process/pod | Per service — pods are Consumers, not Subscribers |
| Handler signature | Per-Message | Batch | Per-Message for notification and webhook work; batch for analytics and log sinks |
| Handler result | boolean success | Three-valued `ACK`/`RETRY`/`REJECT` | Three-valued — poison Messages must skip the retry budget |
| Ack timing | On receipt | After durable processing | After processing, always |
| Concurrency control | Unbounded thread pool | Semaphore sized from `maxInFlight` | Bounded — an unbounded pool exhausts the DB pool first |
| Consumer registry | Persisted heartbeat rows | Broker-managed group membership | Broker-managed when available; persist only if implementing the broker |
| Deduplication scope | Global per Event | Per `(Subscription, Event)` | Per Subscription — Fan-out means many legitimate consumers of one Event |

## Interview Angle

- Say the distinction explicitly and early: Subscriber is a logical identity, Consumer is a process. Interviewers use the two words interchangeably and are watching whether the candidate separates them.
- "How do you scale consumption?" has one correct first answer: add Consumers to the group, up to the partition count. The cap is the interesting part — mentioning it shows the partition model is understood.
- The ack-before-processing bug is a favourite probe. If asked "when do you ack?", answer "after the side effect is durable" and name the failure mode if not.
- Distinguishing `RETRY` from `REJECT` is a strong differentiator: it shows the candidate has thought about poison Messages consuming the retry budget and delaying the queue.
- When Backpressure comes up, point at `maxInFlight` and consumer lag as the concrete lever and the concrete metric, rather than talking about it abstractly.

## Key Takeaways

- Subscriber is a durable logical identity holding Subscriptions; Consumer is an elastic process doing the work. Scaling changes Consumers, never Subscriptions.
- Fan-out happens across Subscriptions; competition happens within a Subscription's consumer group. Every Message goes to exactly one Consumer in the group.
- A Subscriber's contract: reachable, acks only after durable processing, idempotent, and rejects poison Messages loudly.
- `ACK`/`RETRY`/`REJECT` beats a boolean — it keeps unretryable Messages from burning the retry budget.
- Deduplication state is per `(Subscription, Event)` and bounded by the Topic's retention window.
- Backpressure is `maxInFlight` plus a poll size derived from remaining capacity; consumer lag is the metric that distinguishes slow from stopped.
- Next: [Delivery Attempt](../07-delivery-attempt/README.md) records what happens on each individual try.
