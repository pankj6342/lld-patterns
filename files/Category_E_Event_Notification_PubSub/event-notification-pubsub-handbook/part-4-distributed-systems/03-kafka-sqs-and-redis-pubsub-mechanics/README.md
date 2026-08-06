# Kafka, SQS, and Redis Pub-Sub Mechanics

> Three brokers with three different physical models — what each one actually does with a Message, and which Delivery Guarantee each can support.

**Depends on:** [At-Least-Once, Exactly-Once, At-Most-Once](../02-at-least-once-exactly-once-at-most-once/README.md), [Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Subscription](../../part-2-domain-model/04-subscription/README.md)
**Used by:** [Ordering Guarantees](../04-ordering-guarantees/README.md), [Retries, Backoff, and DLQ](../08-retries-backoff-and-dead-letter-queues/README.md), [Distributed Event Bus](../../part-6-case-studies/07-distributed-event-bus/README.md)

## Core Idea

Kafka is a partitioned, replicated, replayable **log**; SQS is a durable **queue** with per-Message leases; Redis Pub/Sub is an in-memory **router** with no storage at all; Redis Streams is a log that fits in RAM. The choice between them is not about throughput numbers — it is about whether a Message must survive a broker restart, whether Ordering matters, whether the same Event must reach many Subscriptions, and whether history must be replayable.

## Concept

### Kafka: an append-only log, partitioned by key

A Kafka Topic is split into partitions; each partition is an ordered, immutable, append-only file replicated to N brokers. A Message is placed in a partition by `hash(key) % partitions`, or round-robin if the key is null.

```mermaid
flowchart LR
    P[Publisher] -->|key=user-42| P1[Partition 0<br/>offsets 0..n]
    P -->|key=user-77| P2[Partition 1]
    P -->|key=user-13| P3[Partition 2]
    P1 --> C1[Consumer A<br/>group=billing]
    P2 --> C2[Consumer B<br/>group=billing]
    P3 --> C2
    P1 --> C3[Consumer C<br/>group=analytics]
    P2 --> C3
    P3 --> C3
```

Four mechanics define everything Kafka can and cannot do:

- **The log is not consumed.** Reading does not remove a Message; it advances a stored *offset*. Retention is time- or size-based, independent of consumption. This is what makes replay a first-class operation: resetting a consumer group's offset to an earlier position reprocesses history, which is how a bad [Notification](../../part-2-domain-model/08-notification/README.md) template rollout gets re-run after a fix.
- **A consumer group is the unit of Subscription.** Every partition is assigned to exactly one consumer in a group; adding consumers beyond the partition count leaves them idle. Multiple groups each get a full independent copy of the stream — this is Kafka's [Fan-out](../../part-3-architecture/04-fan-out-strategies/README.md) mechanism, and it is nearly free because there is one physical copy of the data.
- **Ordering is per-partition only.** Detailed in [Ordering Guarantees](../04-ordering-guarantees/README.md).
- **Rebalances are stop-the-world for the group.** When a consumer joins or leaves, partitions are reassigned and processing pauses. A handler that takes longer than `max.poll.interval.ms` is evicted, triggering a rebalance, which slows the group further — the classic rebalance storm.

Durability is a configuration axis, not a given: `acks=all` with `min.insync.replicas=2` on a replication factor of 3 closes hazard window H2b from [Chapter 1](../01-delivery-guarantees-deep-dive/README.md); `acks=1` does not.

There is no per-Message retry or per-Message DLQ. A failing Message sits at the head of its partition and blocks every Message behind it until the consumer either succeeds, skips it, or publishes it to a separate retry/dead-letter Topic. That skip-and-republish logic is application code — a fact that surprises engineers arriving from SQS.

### SQS: a queue of leased Messages

SQS stores each Message independently and hands out *leases* rather than positions.

```mermaid
sequenceDiagram
    participant C as Consumer
    participant Q as SQS Queue
    C->>Q: ReceiveMessage (long poll 20s)
    Q-->>C: Message + ReceiptHandle<br/>(invisible for VisibilityTimeout)
    C->>C: process
    alt success
        C->>Q: DeleteMessage(ReceiptHandle)
    else failure / crash
        Note over Q: timeout expires -> Message visible again<br/>ApproximateReceiveCount++
    end
    Note over Q: ReceiveCount > maxReceiveCount<br/>-> moved to DLQ automatically
```

The mechanics differ from Kafka in ways that matter for design:

- **Delete is explicit and per-Message.** The Acknowledgment is `DeleteMessage`. There is no offset, so one slow Message does not block others — head-of-line blocking is structurally impossible in a standard queue.
- **Visibility timeout is the redelivery trigger.** It must exceed the p99 handler duration, or the Message is redelivered while still being processed, producing duplicates and eventually spurious DLQ entries. Long handlers should extend the lease (`ChangeMessageVisibility`) rather than raise the default for all Messages.
- **A redrive policy gives DLQ for free.** `maxReceiveCount` plus a target queue is broker-native dead-lettering, with a console-supported redrive back to the source queue. This is the single biggest operational advantage over Kafka for notification workloads.
- **Standard queues are unordered and at-least-once; FIFO queues are ordered per `MessageGroupId`** with a 5-minute dedup window on `MessageDeduplicationId`, capped at 300 TPS per group (3,000 with batching).
- **Consumption is destructive.** Once deleted, a Message is gone. There is no replay. Reprocessing requires the Publisher to re-emit, which means the source of truth must live elsewhere (a database, or an outbox — see [Chapter 5](../05-saga-and-outbox-for-reliable-publishing/README.md)).
- **Fan-out needs SNS.** One SQS queue feeds one logical Subscription. Delivering an Event to five Subscribers means an SNS Topic fanning out to five queues.

### Redis Pub/Sub: a router with no memory

`PUBLISH channel payload` delivers to whoever is connected *at that instant* and then discards the payload. No persistence, no ack, no retry, no replay, no consumer groups.

```mermaid
flowchart TD
    P[PUBLISH events.chat] --> R{Redis}
    R -->|connected| S1[Subscriber 1]
    R -->|connected| S2[Subscriber 2]
    R -->|disconnected| S3[Subscriber 3<br/>Event lost, silently]
```

This is at-most-once by construction and cannot be configured otherwise. It is nonetheless the right tool for a specific, common job: propagating ephemeral state between stateless servers where the next update supersedes the last. Cache invalidation, presence/typing indicators, and WebSocket fan-out across a server fleet (the mechanism in [Real-Time Chat Fan-out](../../part-6-case-studies/06-real-time-chat-fan-out/README.md)) are all correct uses — losing one typing indicator costs nothing, and sub-millisecond latency with trivial operational overhead is worth a lot.

The failure mode to know: a Subscriber that cannot drain fast enough accumulates data in Redis's client output buffer, and on hitting `client-output-buffer-limit pubsub` Redis **disconnects that client**. Redis's answer to [Backpressure](../09-backpressure-and-load-shedding/README.md) is to drop the Subscriber.

### Redis Streams: the durable middle ground

`XADD`/`XREADGROUP` gives an append-only log with consumer groups, per-Message acks (`XACK`), and a Pending Entries List (PEL) tracking delivered-but-unacked Messages. `XAUTOCLAIM` reassigns Messages whose owner died — the equivalent of a visibility timeout. `XPENDING` exposes delivery counts, enabling an application-level DLQ.

Streams support at-least-once properly. The constraint is memory: the stream lives in RAM (with AOF/RDB persistence), so retention is bounded by `MAXLEN`/`MINID` trimming rather than by disk. Streams are the right answer when a durable queue with consumer groups is needed, Redis is already operated, and the working set is measured in millions of entries rather than terabytes.

## Model / Design

```mermaid
flowchart TD
    Q1{Must Events survive<br/>broker restart?} -->|no| RP[Redis Pub/Sub]
    Q1 -->|yes| Q2{Need replay of<br/>historical Events?}
    Q2 -->|yes| K[Kafka]
    Q2 -->|no| Q3{Need per-Message DLQ<br/>with no head-of-line blocking?}
    Q3 -->|yes| Q4{Already on AWS?}
    Q4 -->|yes| SQS[SQS + SNS for fan-out]
    Q4 -->|no| RS[Redis Streams or RabbitMQ]
    Q3 -->|no| K
```

| Dimension | Kafka | SQS (standard) | SQS FIFO | Redis Pub/Sub | Redis Streams |
|---|---|---|---|---|---|
| Storage model | Partitioned disk log | Distributed queue | Distributed queue | None | In-memory log |
| Durability | Replicated, configurable | Replicated across AZs | Replicated across AZs | None | AOF/RDB |
| Retention after consumption | Yes (time/size) | No (deleted) | No | N/A | Yes (until trimmed) |
| Replay | Native (offset reset) | No | No | No | Native (read from id) |
| Guarantee ceiling | Effectively-once; exactly-once Kafka→Kafka | At-least-once | At-least-once + 5-min dedup | At-most-once | At-least-once |
| Ordering | Per partition | None | Per `MessageGroupId` | Per publisher connection, best effort | Per stream |
| Ack unit | Offset (positional) | Per Message (`DeleteMessage`) | Per Message | None | Per Message (`XACK`) |
| Redelivery trigger | Uncommitted offset / rebalance | Visibility timeout | Visibility timeout | None | `XAUTOCLAIM` idle time |
| Native DLQ | No (application-level topic) | Yes (redrive policy) | Yes | No | No (via `XPENDING`) |
| Head-of-line blocking | Yes, per partition | No | Yes, per group | No | Effectively no |
| Fan-out to N Subscriptions | Consumer groups, ~free | Needs SNS → N queues | Needs SNS | Native, ephemeral | Consumer groups |
| Consumer parallelism cap | Partition count | Unbounded | Group count | Unbounded | Unbounded |
| Throughput ceiling | Very high (MB/s per partition) | High, auto-scaling | 300 TPS/group | Very high | High |
| Ops burden | High (self-managed) or medium (MSK) | None (fully managed) | None | Low | Low |

### Choosing per Subscription, not per system

A realistic notification platform uses more than one. A common and defensible topology: Kafka as the durable, replayable spine for domain Events; SQS queues per outbound Channel worker pool so a struggling SMS provider cannot head-of-line-block email; Redis Pub/Sub for in-app WebSocket fan-out where loss is acceptable.

```mermaid
flowchart LR
    SVC[Domain services] --> K[(Kafka: domain events)]
    K --> R[Router / fan-out worker]
    R --> QE[SQS: email]
    R --> QS[SQS: sms]
    R --> QP[SQS: push]
    R --> RPS[Redis Pub/Sub: in-app]
    QE --> WE[Email workers]
    QS --> WS[SMS workers]
    QP --> WP[Push workers]
    QE -.->|redrive| DLQ[(DLQ)]
    QS -.->|redrive| DLQ
    QP -.->|redrive| DLQ
```

Kafka carries facts; SQS carries per-Recipient work items. That split exists because facts need replay and Ordering, while work items need independent retry and per-item dead-lettering.

## Code

The broker should not leak into handler code. A thin port keeps the guarantee explicit and the broker swappable:

```java
package com.handbook.events.broker;

public interface EventBroker {
    void publish(String topic, String partitionKey, EventEnvelope envelope);
    Subscription subscribe(String topic, String consumerGroup, EventHandler handler);
}

public interface EventHandler {
    /** Return DONE to acknowledge, RETRY to trigger redelivery, DEAD_LETTER to give up. */
    HandlerOutcome handle(EventEnvelope envelope, DeliveryContext context);
}

public record DeliveryContext(int attemptNo, Instant firstDeliveredAt, String brokerRef) {}
```

`attemptNo` is deliberately part of the contract: Kafka does not supply it (the handler must derive it from a header or a store), SQS supplies `ApproximateReceiveCount`, and Redis Streams supplies the PEL delivery counter. Normalizing it here is what lets one retry policy ([Chapter 8](../08-retries-backoff-and-dead-letter-queues/README.md)) work across all three.

The SQS adapter maps outcomes onto lease operations:

```java
@Override
public void poll(String queueUrl, EventHandler handler) {
    var request = ReceiveMessageRequest.builder()
            .queueUrl(queueUrl).maxNumberOfMessages(10)
            .waitTimeSeconds(20)                       // long poll: fewer empty receives
            .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)
            .build();

    for (Message message : sqs.receiveMessage(request).messages()) {
        var context = new DeliveryContext(
                Integer.parseInt(message.attributes()
                        .get(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)),
                Instant.now(), message.messageId());

        switch (handler.handle(parse(message), context)) {
            case DONE -> delete(queueUrl, message);          // the Acknowledgment
            case RETRY -> { /* leave it: visibility timeout redelivers */ }
            case DEAD_LETTER -> { deadLetter(message); delete(queueUrl, message); }
        }
    }
}
```

The `RETRY` branch doing nothing is the point: in a leased-queue model, *not* acknowledging is the retry mechanism. Explicitly deleting after dead-lettering is what prevents a poison Message from cycling forever.

## Tradeoffs

| Decision | Choose | Because |
|---|---|---|
| Kafka vs SQS for outbound Notification work | SQS | Per-Message DLQ and no head-of-line blocking matter more than replay for per-Recipient work |
| Kafka vs SQS for domain Events | Kafka | Replay and cheap multi-Subscription fan-out are the requirements |
| Redis Pub/Sub vs Streams | Pub/Sub only when loss is acceptable | Pub/Sub cannot be made durable; using it for real Notifications guarantees silent gaps |
| SQS FIFO vs standard | Standard unless Ordering is a stated requirement | FIFO's 300 TPS/group cap becomes the system's throughput ceiling |
| One broker for everything | No | Guarantee needs differ per Subscription; forcing one broker overpays or underprotects |
| Self-managed Kafka | Only with a platform team | Rebalances, partition rebalancing, and retention tuning are full-time operational work |

## Interview Angle

- The strongest signal is naming the *physical* difference — log with offsets versus queue with leases — before comparing features. Everything else follows from it.
- Expect "why not just use Kafka for the SMS queue?" The answer is head-of-line blocking: one Recipient with an unroutable number stalls its whole partition, and Kafka has no native per-Message DLQ.
- Knowing that SQS FIFO caps at 300 TPS per `MessageGroupId` is a concrete, checkable detail interviewers use to separate reading from experience.
- Volunteering that Redis Pub/Sub *disconnects* slow Subscribers rather than buffering them shows understanding of backpressure semantics, not just API surface.
- Common wrong answer: "Kafka guarantees ordering." It guarantees ordering per partition, and only if `max.in.flight.requests` is constrained or the idempotent producer is enabled.

## Key Takeaways

- Kafka is a replayable partitioned log: consumption advances offsets, fan-out via consumer groups is nearly free, ordering is per-partition, and retry/DLQ is application code.
- SQS is a lease-based queue: per-Message ack, visibility timeout as the redelivery trigger, native redrive DLQ, no replay, and fan-out requires SNS.
- Redis Pub/Sub is at-most-once by construction and drops slow Subscribers; Redis Streams is the durable variant with consumer groups and a Pending Entries List.
- Head-of-line blocking is the deciding factor for per-Recipient Notification work; replay is the deciding factor for domain Events.
- Normalize `attemptNo` behind a broker port so retry and DLQ policy is written once regardless of broker.
- Real platforms combine brokers deliberately: a log for facts, queues for work items, a router for ephemeral fan-out.

## Further Reading

- Kafka documentation: "Consumer Groups and Partition Assignment", and the `KIP-98` design notes on the idempotent producer.
- AWS SQS Developer Guide: visibility timeout, redrive policy, and FIFO deduplication semantics.
- Redis documentation: `client-output-buffer-limit` and the Streams `XAUTOCLAIM`/`XPENDING` commands.
