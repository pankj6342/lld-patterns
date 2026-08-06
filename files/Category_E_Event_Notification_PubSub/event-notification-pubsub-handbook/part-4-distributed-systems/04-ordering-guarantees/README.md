# Ordering Guarantees

> Ordering is bought with a serialization point; the partition key decides where that point sits and how much parallelism it costs.

**Depends on:** [Kafka, SQS, and Redis Pub-Sub Mechanics](../03-kafka-sqs-and-redis-pubsub-mechanics/README.md), [Delivery Guarantees Deep Dive](../01-delivery-guarantees-deep-dive/README.md), [Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md)
**Used by:** [Saga and Outbox](../05-saga-and-outbox-for-reliable-publishing/README.md), [Clock Drift and Event Ordering](../10-clock-drift-and-event-ordering/README.md), [Social Feed and Activity Notifications](../../part-6-case-studies/08-social-feed-and-activity-notifications/README.md)

## Core Idea

Ordering is not a broker feature to enable; it is a throughput budget to spend. Every Ordering guarantee is implemented by forcing a set of Events through a single sequential path — one partition, one queue group, one consumer thread. The design question is never "do we want Ordering?" (everyone does) but "what is the smallest scope in which Ordering is actually required?", because that scope becomes the unit of parallelism.

## Concept

### Ordering scopes, from cheapest to most expensive

```mermaid
flowchart TD
    N[No ordering<br/>parallelism = unbounded] --> K[Per-key ordering<br/>parallelism = distinct keys]
    K --> P[Per-partition ordering<br/>parallelism = partition count]
    P --> G[Global total ordering<br/>parallelism = 1]
```

- **No Ordering.** Any Delivery may overtake any other. Correct when Events are commutative or self-contained: "temperature reading = 21.4°C at T", "user clicked button". Most telemetry and most Notifications fall here.
- **Per-key Ordering.** Events sharing a key are delivered in publish order relative to each other; Events with different keys have no relationship. This is what virtually every real system needs, and what Kafka partitions and SQS FIFO `MessageGroupId` implement.
- **Per-partition Ordering.** The mechanism behind per-key Ordering. Multiple keys share a partition, so the *guarantee* is stronger than requested (unrelated Events are also ordered) while providing no extra value — pure coupling.
- **Global total Ordering.** Every Event in the Topic delivered in one agreed sequence. Requires a single writer and a single reader, or consensus per Event.

### Why global Ordering does not scale

A total order requires that every Event pass through one serialization point. That point is a single partition leader accepting appends and a single consumer reading them. Consequences:

- Write throughput is capped by one broker's single-partition append rate, and cannot be increased by adding brokers.
- Read throughput is capped by one consumer's handler latency. At 5 ms per Notification, a globally ordered pipeline delivers 200/sec — three orders of magnitude below what a partitioned pipeline reaches on the same hardware.
- Availability degrades: the single partition leader is a single point of failure, and its failover window is a full pipeline stall.
- Head-of-line blocking becomes total. One poison Message stops *all* Delivery, not one key's Delivery.

The scaling failure is structural, not an implementation detail. Anything approximating global order across nodes needs consensus (Raft/Paxos) or a central sequencer per Event, adding a round trip to every publish.

### Per-key Ordering: the practical answer

```mermaid
flowchart LR
    subgraph Publisher
        E1[order-9 created]
        E2[order-9 paid]
        E3[order-4 created]
    end
    E1 -->|key=order-9| P0[Partition 0]
    E2 -->|key=order-9| P0
    E3 -->|key=order-4| P1[Partition 1]
    P0 --> C0[Consumer 0<br/>sees created, then paid]
    P1 --> C1[Consumer 1<br/>independent]
```

Correctness comes from a simple property: `hash(key) % partitionCount` is deterministic, so all Events for a key land in one partition, and one partition is read by exactly one consumer per group in offset order. Ordering is therefore an *emergent* property of key stability plus single-consumer-per-partition assignment.

### The partition key is a domain decision

Choosing the key determines what Ordering the system actually has. This is the most consequential single decision in an event pipeline, and it is usually made by accident.

| Partition key | Ordering obtained | Parallelism | Failure mode |
|---|---|---|---|
| `null` (round robin) | None | Maximum | State-mutating handlers see updates out of order |
| `recipientId` | All Events for one Recipient ordered | Number of Recipients | One high-volume Recipient becomes a hot partition |
| `aggregateId` (e.g. `orderId`) | One entity's lifecycle ordered | Number of entities | Cross-entity Events unordered (usually fine) |
| `tenantId` | Whole tenant serialized | Number of tenants | Severe skew: a large tenant saturates one partition |
| `eventType` | Same type ordered | Number of types | Very few keys, catastrophic skew, no useful guarantee |
| `region + aggregateId` | Entity-ordered with regional locality | High | Rebalancing on region growth is awkward |

For a notification system the honest answer is usually `recipientId`: what a user must never see out of order is the sequence of Notifications addressed to *them*. "Your order shipped" arriving before "your order was confirmed" is the visible defect; two different users' Notifications interleaving is invisible.

### Ordering breaks in four ways people forget

Choosing a key is necessary but not sufficient. Four mechanisms silently violate the guarantee:

1. **Concurrent in-flight requests on the producer.** With retries enabled and more than one in-flight batch per connection, a failed-then-retried batch can be appended *after* a later batch. Kafka's `enable.idempotence=true` (which pins `max.in.flight.requests.per.connection` ≤ 5 and sequences appends) fixes this; without it, `max.in.flight=1` is required, at a large throughput cost.
2. **Repartitioning.** Increasing partition count changes `hash(key) % n`, so a key's Events split across old and new partitions. In-flight Ordering for that key is broken permanently at the boundary. Over-provision partitions up front; changing the count is a data-model migration, not a scaling knob.
3. **Parallel handlers inside one consumer.** Reading a partition sequentially and dispatching to a thread pool discards Ordering entirely — the guarantee ends where the handler hands off. To parallelize while preserving per-key Ordering, shard the pool by key so each key maps to a fixed thread.
4. **Retries with a shared retry Topic.** Message A fails and is republished to a retry Topic with a 30-second delay; Message B for the same key succeeds immediately. B is now processed before A. Retries and Ordering are fundamentally in tension — this is examined in [Chapter 8](../08-retries-backoff-and-dead-letter-queues/README.md), and the only clean resolutions are to block the key on failure or to abandon Ordering for retried Events.

```mermaid
sequenceDiagram
    participant B as Broker
    participant C as Consumer
    participant R as Retry topic
    B->>C: E1 (key=u9) fails
    C->>R: republish E1 with 30s delay
    B->>C: E2 (key=u9) succeeds
    Note over C: E2 processed at T+0
    R->>C: E1 redelivered at T+30
    Note over C: order inverted for key u9
```

### Hot partitions

Per-key Ordering assumes key cardinality is high and distribution is roughly even. When one key dominates — a celebrity account in a feed system, a single large tenant, a firehose IoT device — its partition becomes the bottleneck while others idle. Mitigations, in order of preference:

- **Split the key** (`recipientId + notificationCategory`) if the domain allows partial ordering. This is usually acceptable: transactional and marketing Notifications rarely need mutual ordering.
- **Route hot keys to dedicated partitions** via a custom partitioner, giving them their own capacity without reshuffling everything.
- **Drop Ordering for the hot key specifically** and rely on Idempotency plus version numbers in the payload so the handler can discard stale updates.

The third option deserves emphasis: carrying a monotonic `version` or sequence number *inside* the Event lets a handler reject out-of-order updates (`if (incoming.version <= stored.version) skip`). That converts an Ordering requirement into an Idempotency requirement, which parallelizes freely. It is often the better engineering trade.

## Model / Design

```mermaid
flowchart TD
    Q1{Do any two Events<br/>conflict if reordered?} -->|no| NO[No ordering.<br/>Partition round-robin]
    Q1 -->|yes| Q2[Identify the smallest scope<br/>in which they conflict]
    Q2 --> Q3{Can the handler detect<br/>staleness from the payload?}
    Q3 -->|yes: version/sequence field| V[Version-check + Idempotency.<br/>No ordering guarantee needed]
    Q3 -->|no| Q4{Is the scope's key<br/>high-cardinality and even?}
    Q4 -->|yes| PK[Per-key ordering:<br/>partition by that key]
    Q4 -->|no| HK[Split the key or<br/>dedicate partitions to hot keys]
```

Two rules make this operational. First, **write the ordering scope into the Subscription contract**, not into tribal knowledge: a Subscription declares `orderingScope = RECIPIENT` or `NONE`, and the router refuses to publish an Event lacking that key. Second, **make the key part of the Event envelope**, not derived at publish time by each Publisher — divergent key derivation across services is a classic source of silently split ordering.

```mermaid
classDiagram
    class EventEnvelope {
        +UUID eventId
        +String topic
        +String partitionKey
        +long aggregateVersion
        +Instant occurredAt
        +Map~String,String~ headers
        +byte[] payload
    }
    class Subscription {
        +UUID id
        +String topic
        +OrderingScope orderingScope
        +DeliveryGuarantee guarantee
    }
    Subscription --> EventEnvelope : consumes
```

`aggregateVersion` is what makes the version-check path in the decision tree possible; `partitionKey` is what makes the per-key path possible. An envelope carrying both leaves the choice to the Subscription rather than the Publisher.

## Code

Preserving per-key Ordering while using a thread pool requires key-affine dispatch — not a plain executor:

```java
package com.handbook.events.consumer;

/** Routes each partition key to a fixed single-threaded executor so per-key order survives. */
public final class KeyAffineDispatcher implements AutoCloseable {

    private final List<ExecutorService> lanes;

    public KeyAffineDispatcher(int laneCount) {
        this.lanes = IntStream.range(0, laneCount)
                .mapToObj(i -> Executors.newSingleThreadExecutor(
                        Thread.ofPlatform().name("lane-" + i).factory()))
                .toList();
    }

    public void submit(String partitionKey, Runnable task) {
        int lane = Math.floorMod(partitionKey.hashCode(), lanes.size());
        lanes.get(lane).execute(task);   // same key -> same lane -> sequential
    }

    @Override public void close() { lanes.forEach(ExecutorService::shutdown); }
}
```

The trap this avoids: `Math.abs(hashCode())` overflows to a negative value for `Integer.MIN_VALUE`; `floorMod` does not.

For the version-check alternative, the handler enforces Ordering at the write instead of at the transport:

```java
@Transactional
public void applyPreferenceUpdate(EventEnvelope envelope) {
    var update = decode(envelope);
    int rows = preferences.applyIfNewer(update.recipientId(),
                                        update.payload(),
                                        envelope.aggregateVersion());
    if (rows == 0) {
        log.debug("stale event {} v{} ignored", envelope.eventId(), envelope.aggregateVersion());
    }
}
```

```sql
-- applyIfNewer: last-write-wins by version, not by arrival time
UPDATE preferences
   SET payload = :payload, version = :version, updated_at = now()
 WHERE recipient_id = :recipientId
   AND version < :version;
```

This single `WHERE version < :version` clause replaces an entire Ordering guarantee for state-replacement Events. It does not work for Events that must be *applied cumulatively* (increments, appends) — those genuinely need Ordering or a commutative representation such as a counter table with per-Event rows.

## Database

When Ordering must be reconstructed after the fact — for auditing, or because a Subscription reads from a table rather than a stream — a per-key sequence column is the reliable mechanism:

```sql
CREATE TABLE event_log (
    id            UUID PRIMARY KEY,
    partition_key VARCHAR(128) NOT NULL,
    key_sequence  BIGINT       NOT NULL,   -- monotonic per partition_key
    topic         VARCHAR(128) NOT NULL,
    occurred_at   TIMESTAMPTZ  NOT NULL,
    payload       JSONB        NOT NULL,
    UNIQUE (partition_key, key_sequence)
);

CREATE INDEX idx_event_log_key_seq ON event_log(partition_key, key_sequence);
```

The `UNIQUE (partition_key, key_sequence)` constraint is doing real work: it makes a gap or a duplicate sequence number detectable, so a Subscriber can assert "I have seen 1..N contiguously" before applying Event N+1. Note the ordering column is a *sequence*, not `occurred_at` — timestamps from multiple nodes are not a valid ordering key, for reasons developed in [Clock Drift and Event Ordering](../10-clock-drift-and-event-ordering/README.md).

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Ordering scope | Global total order | Per-key order | Per-key, always. Global order is a design failure outside of ledgers with a single writer. |
| Enforcement point | Transport (partitioning) | Handler (version check) | Version check where Events are state replacements; transport where they are cumulative. |
| Parallelism inside a consumer | Single-threaded per partition | Key-affine lanes | Key-affine lanes: same guarantee, N× throughput. |
| Hot key handling | Bigger partition | Split key or dedicated partition | Split the key; scaling one partition has a hard ceiling. |
| Partition count | Grow as needed | Over-provision up front | Over-provision. Repartitioning permanently breaks per-key order at the boundary. |
| Ordering vs retries | Block the key on failure | Send to retry topic, accept reorder | Depends on whether the handler is version-aware; be explicit, never accidental. |

## Interview Angle

- The expected answer to "how do you guarantee ordering?" is *per-key via partition key*, immediately followed by naming the parallelism cost. Candidates who say "we'll use a single partition" have not costed it.
- High-signal follow-up to volunteer: retries break Ordering. Almost nobody raises this unprompted, and it is the most common real-world ordering bug.
- Expect "what happens when you add partitions?" The correct answer is that `hash(key) % n` changes and per-key Ordering is violated across the change — it is a migration, not a scale-up.
- Proposing a `version` field so the handler can reject stale updates shows the candidate knows Ordering can be traded for Idempotency. This is the answer that distinguishes senior from staff.
- Common wrong answer: sorting by event timestamp on the consumer to "restore" order. Clocks across producers are not comparable, and sorting requires unbounded buffering.

## Key Takeaways

- Ordering is implemented by serialization, so its scope is inversely proportional to achievable parallelism.
- Global total Ordering caps write throughput at one partition and read throughput at one consumer; it is almost never the right requirement.
- Per-key Ordering via a stable partition key is the practical target; for notification systems that key is usually `recipientId`.
- Ordering silently breaks from concurrent in-flight producer batches, repartitioning, thread pools inside consumers, and delayed retry topics.
- A monotonic version in the Event payload converts an Ordering requirement into an Idempotency requirement, which parallelizes freely — prefer it for state-replacement Events.
- Hot keys defeat per-key Ordering's assumptions; split the key or dedicate capacity rather than scaling one partition.
