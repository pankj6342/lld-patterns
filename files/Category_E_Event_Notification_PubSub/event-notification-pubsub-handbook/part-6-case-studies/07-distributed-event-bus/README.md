# Distributed Event Bus

> Build the broker itself: partitioned durable Topics, consumer groups, offset commits, rebalancing, and replication — the machinery every earlier case study assumed was already there.

**Depends on:** [Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Kafka, SQS, and Redis Pub-Sub Mechanics](../../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md), [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md), [At-Least-Once, Exactly-Once, At-Most-Once](../../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md), [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Subscriber and Consumer](../../part-2-domain-model/06-subscriber-and-consumer/README.md)
**Used by:** [Social Feed and Activity Notifications](../08-social-feed-and-activity-notifications/README.md), [IoT Sensor Event Pipeline](../10-iot-sensor-event-pipeline/README.md), [Generic Notification Engine](../12-generic-notification-engine/README.md)

## Core Idea

Every previous case study treated the broker as a given. This one builds it. A distributed event bus is a replicated, append-only log sharded into partitions, plus two pieces of bookkeeping: which consumer owns which partition, and how far each consumer group has read. Once those three things — log, assignment, offset — are designed correctly, everything else the reader knows about Kafka (replay, fan-out via consumer groups, per-partition Ordering, at-least-once Delivery) falls out as a consequence rather than a feature.

## Concept

### Requirements

Functional:

| # | Requirement |
|---|---|
| F1 | A Publisher appends an Event to a named Topic with an optional partition key; the bus returns `(partition, offset)` |
| F2 | A Topic is created with a fixed partition count, replication factor, and retention window |
| F3 | Events within one partition are delivered in append order to every Subscriber |
| F4 | A Subscriber joins a consumer group; each partition is owned by exactly one member of that group |
| F5 | Multiple consumer groups read the same Topic independently — Fan-out costs one physical copy |
| F6 | Consumption does not delete; a group may reset its committed offset and replay history |
| F7 | Offsets are committed durably so a restarted consumer resumes where it left off |
| F8 | Membership changes trigger a rebalance that reassigns partitions without losing or double-owning any |

Non-functional targets, which are what actually constrain the design:

- 500 000 Events/s aggregate ingest, average payload 1 KB.
- p99 publish latency under 15 ms with `acks=all`.
- Zero acknowledged-Event loss with replication factor 3 and two in-sync replicas.
- 7-day retention, replayable from any offset within it.
- Broker restart recovers all committed data without operator action.

Explicit non-goals, stated so the design stays honest: no per-Event Delivery ordering across partitions, no per-Event Dead Letter Queue (that is application-level, as established in the [broker mechanics chapter](../../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md)), and no server-side filtering — a Subscription here is coarse, at Topic granularity.

### Architecture

Three planes, deliberately separated because they have different consistency needs.

```mermaid
flowchart TD
    subgraph CP[Control plane - strongly consistent, low volume]
        CTRL[Controller<br/>leader election, ISR, assignment]
        META[(Metadata store<br/>PostgreSQL / Raft)]
        COORD[Group Coordinator]
        CTRL --- META
        COORD --- META
    end
    subgraph DP[Data plane - high volume, per-partition]
        B1[Broker 1<br/>partition leaders + followers]
        B2[Broker 2]
        B3[Broker 3]
    end
    PUB[Publisher client<br/>partitioner + batcher] --> B1
    PUB --> B2
    SUB[Consumer client<br/>fetcher + offset manager] --> B2
    SUB --> B3
    SUB -.->|join, heartbeat, commit| COORD
    PUB -.->|topic metadata| CTRL
    B1 <-->|replication fetch| B2
    B2 <-->|replication fetch| B3
```

The control plane handles kilobytes per second and needs linearizable decisions (who is the leader for partition 4?). The data plane handles gigabytes per second and needs nothing more than a per-partition append lock. Conflating them is the classic mistake: putting Event bodies in the metadata store, or putting leader election in the append path, destroys one dimension to serve the other.

### The partition is the unit of everything

A Topic is a logical name. A partition is the physical object: an ordered, immutable sequence of Events with monotonically increasing offsets, stored as a series of segment files on one leader broker and replicated to followers.

The partition is simultaneously the unit of Ordering, of parallelism, of replication, and of ownership. That single fact explains most of the bus's behaviour:

- Ordering is per-partition because a partition has one writer and one file.
- Consumer parallelism caps at the partition count because a partition is owned by one group member.
- A hot partition key cannot be scaled out, because the key deterministically maps to one partition.

```mermaid
flowchart LR
    E["Event key=account-42"] --> H["hash key mod P"]
    H --> P2["Partition 2 leader on Broker 2"]
    P2 --> S0["segment 0 : offsets 0-99999"]
    P2 --> S1["segment 1 : offsets 100000-199999"]
    P2 --> SA["active segment : appends here"]
    P2 -.->|replicate| F1["Follower on Broker 3"]
    P2 -.->|replicate| F2["Follower on Broker 1"]
```

Segments matter for two operational reasons. Retention becomes deleting whole files rather than compacting a single enormous one, and recovery after a crash only needs to validate the tail of the active segment. Each segment carries a sparse `.index` mapping every Nth offset to a byte position, so a fetch from an arbitrary offset is a binary search over a few kilobytes plus a sequential read — not a scan.

### The high watermark: what a Subscriber is allowed to see

An append is written to the leader immediately, but it is not yet safe. If the leader dies before followers copy it, the Event vanishes. The bus therefore tracks two positions per partition: the **log end offset** (last byte the leader has) and the **high watermark** (last offset replicated to all in-sync replicas). Consumers may only read up to the high watermark.

```mermaid
sequenceDiagram
    participant P as Publisher
    participant L as Partition leader
    participant F1 as Follower A (ISR)
    participant F2 as Follower B (ISR)
    participant C as Consumer

    P->>L: Produce(batch, acks=all)
    L->>L: append to active segment, fsync policy applies
    F1->>L: Fetch(offset=101)
    F2->>L: Fetch(offset=101)
    L-->>F1: records 101..150
    L-->>F2: records 101..150
    F1->>L: Fetch(offset=151) implies ack of 150
    F2->>L: Fetch(offset=151) implies ack of 150
    L->>L: high watermark = 150
    L-->>P: Ack(partition=2, baseOffset=101)
    C->>L: Fetch(offset=101, maxBytes=1MB)
    L-->>C: records 101..150 (never beyond high watermark)
```

Two design points hide in that diagram. Followers acknowledge implicitly by asking for the next offset, which removes a whole ack message type from the protocol. And the Publisher's Acknowledgment is deliberately sent *after* the high watermark advances — that ordering is precisely what makes "acknowledged means durable" true, closing the publish-side hazard window described in [Delivery Guarantees Deep Dive](../../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md).

### Consumer groups, offsets, and rebalancing

A consumer group is the bus's implementation of a durable [Subscription](../../part-2-domain-model/04-subscription/README.md). The group's state is small: a generation number, a member list, an assignment, and one committed offset per partition.

```mermaid
stateDiagram-v2
    [*] --> EMPTY
    EMPTY --> PREPARING_REBALANCE : first member joins
    PREPARING_REBALANCE --> ASSIGNING : all members joined or join timeout
    ASSIGNING --> STABLE : leader publishes assignment, members sync
    STABLE --> PREPARING_REBALANCE : member joins, leaves, or heartbeat expires
    STABLE --> STABLE : heartbeat, fetch, commit
    PREPARING_REBALANCE --> EMPTY : last member leaves
    STABLE --> DEAD : group deleted after retention
```

Every transition into `PREPARING_REBALANCE` increments the generation. That integer is the fencing token: a commit request carrying an old generation is rejected, which is what stops a partition's previous owner — a paused JVM that has not yet noticed it was evicted — from overwriting the new owner's offset with a stale value. Without generation fencing, a long garbage-collection pause silently rewinds a consumer group.

Assignment strategy is a real choice. Eager assignment revokes every partition from every member and reassigns from scratch, which is simple and stops the whole group for the duration. Cooperative (incremental) assignment revokes only the partitions that must move, so members keep processing their unaffected partitions. For a bus feeding Notification workers, cooperative assignment is the correct default: a 30-second eager rebalance during a rolling deploy is a 30-second Delivery outage for every Recipient, not just the ones on moved partitions.

Offset commit timing decides the [Delivery Guarantee](../../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md), and the bus should not hide it:

| Commit point | Guarantee | Consequence |
|---|---|---|
| Before processing | At-most-once | Crash loses the in-flight batch |
| After processing | At-least-once | Crash reprocesses the batch |
| Atomically with the side effect | Effectively-once | Requires the side effect to be in the same store as the offset |

The bus offers only at-least-once and gives consumers the tools to be idempotent. Advertising exactly-once at the broker level, when the side effect is an SMS or an HTTP call, would be a lie — the argument is made in full in [At-Least-Once, Exactly-Once, At-Most-Once](../../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md).

### Failure handling

The interesting failure is leader loss with unreplicated tail data.

```mermaid
sequenceDiagram
    participant C as Consumer
    participant L1 as Broker 2 (old leader, epoch 7)
    participant CTRL as Controller
    participant L2 as Broker 3 (new leader, epoch 8)

    Note over L1: log end offset 1200, high watermark 1150
    L1--xCTRL: heartbeat lost
    CTRL->>CTRL: remove Broker 2 from ISR
    CTRL->>L2: become leader, epoch 8
    L2->>L2: log end offset 1150 (never had 1151..1200)
    C->>L2: Fetch(offset=1151, lastEpoch=7)
    L2-->>C: FENCED_LEADER_EPOCH, truncate to 1150
    C->>C: discard local buffer beyond 1150, resume at 1150
    Note over L1: rejoins as follower, truncates 1151..1200
    L1->>L2: Fetch(offset=1150)
```

Offsets 1151–1200 are lost, and that is *correct*: they were never acknowledged to the Publisher, because the high watermark never reached them. A Publisher using `acks=all` saw a timeout and will retry. The epoch number is what makes the truncation safe — without it, the returning old leader could serve records that no longer exist in the authoritative log, and two consumers would disagree about what offset 1160 contains.

Other failures and their designed responses:

- **Follower falls behind** beyond `replica.lag.time.max.ms` → removed from ISR. The high watermark stops waiting for it, so publish latency recovers while durability degrades. If ISR would drop below `min.insync.replicas`, the leader rejects `acks=all` produces instead of silently weakening the guarantee.
- **Consumer stalls in a handler** longer than the poll interval → coordinator expires its heartbeat and rebalances its partitions away. The fix is not a longer timeout; it is bounded batch sizes and moving slow work off the poll thread.
- **Poison Event at a partition head** → the consumer cannot skip without breaking Ordering, so it republishes to a retry Topic and advances. That application-level DLQ is the same mechanism used in [Retries, Backoff, and Dead Letter Queues](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md).
- **Slow consumer group** → Backpressure is expressed as lag, not as flow control. The bus never blocks the Publisher; it lets lag grow until retention deletes unread data. That is the deliberate tradeoff of a log, and it is why lag must be alerted on. Broker-enforced per-client quotas (throttled fetch responses) are the one place the bus pushes back, covered generally in [Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md).

### APIs

The control plane is REST; the data plane is a binary protocol over persistent TCP connections, because a per-Event HTTP request would spend more on framing than on payload.

| Operation | Surface | Notes |
|---|---|---|
| `POST /v1/topics` | REST | `{name, partitions, replicationFactor, retentionHours}`; 409 on existing name; partition count is immutable downward |
| `GET /v1/topics/{name}` | REST | Partition list with leader, ISR, log end offset, high watermark |
| `POST /v1/groups/{group}/offsets` | REST | Administrative offset reset for replay; requires the group to have no active members, else 409 |
| `GET /v1/groups/{group}/lag` | REST | Per-partition `highWatermark - committedOffset`; the primary operational metric |
| `Produce(topic, partition, producerId, seq, batch, acks)` | Binary | Returns `baseOffset`; `seq` provides broker-side Deduplication |
| `Fetch(topic, partition, offset, maxBytes, lastEpoch)` | Binary | Returns records plus high watermark, or a truncation instruction |
| `JoinGroup / SyncGroup / Heartbeat / CommitOffset` | Binary | All carry the generation for fencing |

Idempotent publish deserves its own note. The Publisher client attaches a `producerId` and a per-partition monotonic `seq`. The leader keeps the last five sequence numbers per producer per partition and drops a duplicate append, returning the original offset. This eliminates duplicates caused by *produce retries* — the most common duplicate source in practice — without claiming exactly-once end to end.

## Model / Design

```mermaid
classDiagram
    class PartitionLog {
        +TopicPartition id
        +long logEndOffset
        +long highWatermark
        +int leaderEpoch
        +append(RecordBatch) long
        +read(long offset, int maxBytes) FetchResult
        +truncateTo(long offset)
    }
    class LogSegment {
        +long baseOffset
        +Path logFile
        +OffsetIndex index
        +append(RecordBatch)
        +positionFor(long offset) int
    }
    class Partitioner {
        +int partitionFor(String key, int count)
    }
    class ReplicaManager {
        +Set~Integer~ inSyncReplicas
        +onFollowerFetch(int broker, long offset)
        +maybeAdvanceHighWatermark()
    }
    class GroupCoordinator {
        +joinGroup(String group, String member) JoinResult
        +syncGroup(String group, int generation) Assignment
        +heartbeat(String group, String member, int generation)
        +commitOffset(OffsetCommit) void
    }
    class PartitionAssignor {
        +assign(members, partitions) Assignment
    }
    class OffsetStore {
        +commit(String group, TopicPartition tp, long offset, int generation)
        +committed(String group, TopicPartition tp) long
    }
    PartitionLog "1" --> "many" LogSegment
    PartitionLog --> ReplicaManager
    GroupCoordinator --> PartitionAssignor
    GroupCoordinator --> OffsetStore
```

Concurrency model, which is where a from-scratch bus is usually got wrong:

- **One writer per partition.** Appends take a per-partition lock and assign offsets under it. Offsets must be dense and gap-free, so they cannot be handed out optimistically.
- **Lock-free reads.** Readers do positional reads against immutable bytes below the high watermark, so any number of consumer groups read concurrently with the writer and with each other. Immutability is what removes read locks entirely.
- **`fsync` is decoupled from `ack`.** Durability comes from replication to other machines' page caches, not from hitting one machine's platter on every append. Synchronous `fsync` per batch costs an order of magnitude in throughput and protects only against simultaneous power loss across the whole ISR.
- **Zero-copy transfer.** Fetch responses are served with `FileChannel.transferTo`, keeping payload bytes out of JVM heap; the broker's heap holds indexes and metadata, not Events.
- **Coordinator serialization per group.** All group state transitions for one group are handled on a single-threaded executor keyed by group id, which turns rebalance correctness into ordinary sequential logic instead of a lock protocol.

## Code

The partition log — append and read, with the high watermark constraint made explicit:

```java
package com.handbook.events.bus.log;

public final class PartitionLog {

    private final TopicPartition id;
    private final Deque<LogSegment> segments = new ArrayDeque<>();
    private final ReentrantLock appendLock = new ReentrantLock();
    private volatile long logEndOffset;
    private volatile long highWatermark;
    private volatile int leaderEpoch;

    /** Single-writer append. Offsets are assigned under the lock so the log has no gaps. */
    public long append(RecordBatch batch) {
        appendLock.lock();
        try {
            long baseOffset = logEndOffset;
            LogSegment active = activeSegmentFor(baseOffset);
            active.append(batch.withBaseOffset(baseOffset, leaderEpoch));
            logEndOffset = baseOffset + batch.count();
            return baseOffset;
        } finally {
            appendLock.unlock();
        }
    }

    /** Lock-free read: bytes below the high watermark are immutable and replicated. */
    public FetchResult read(long offset, int maxBytes, int lastSeenEpoch) {
        if (lastSeenEpoch < leaderEpoch && offset > highWatermark) {
            return FetchResult.truncateTo(highWatermark, leaderEpoch);
        }
        long limit = highWatermark;                     // never expose unreplicated tail
        if (offset >= limit) return FetchResult.empty(limit);
        LogSegment segment = segmentContaining(offset);
        return FetchResult.records(segment.readFrom(offset, maxBytes, limit), limit);
    }
}
```

High watermark advancement, driven entirely by follower fetch positions:

```java
@Component
public class ReplicaManager {

    private final Map<TopicPartition, NavigableMap<Integer, Long>> followerOffsets = new ConcurrentHashMap<>();
    private final int minInSyncReplicas;

    public void onFollowerFetch(TopicPartition tp, int brokerId, long fetchOffset) {
        followerOffsets.computeIfAbsent(tp, k -> new ConcurrentSkipListMap<>())
                       .put(brokerId, fetchOffset - 1);   // asking for N implies it holds N-1
        maybeAdvanceHighWatermark(tp);
    }

    private void maybeAdvanceHighWatermark(TopicPartition tp) {
        PartitionLog log = logs.get(tp);
        Collection<Long> isrOffsets = followerOffsets.get(tp).values();
        if (isrOffsets.size() + 1 < minInSyncReplicas) return;   // leader counts as one
        long candidate = Math.min(log.logEndOffset(), isrOffsets.stream().mapToLong(Long::longValue).min().orElse(-1));
        log.advanceHighWatermark(candidate);                     // monotonic, never decreases
    }
}
```

Produce handling with broker-side Deduplication, which is what makes publish retries safe:

```java
@Service
public class ProduceService {

    private final ProducerStateCache producerState;   // last 5 seq per (producerId, partition)

    public ProduceResponse produce(ProduceRequest request) {
        PartitionLog log = logs.leaderFor(request.topicPartition());
        if (request.acks() == Acks.ALL && !replicas.hasMinIsr(request.topicPartition())) {
            throw new NotEnoughReplicasException(request.topicPartition());
        }
        Optional<Long> alreadyWritten = producerState.offsetOf(
                request.producerId(), request.topicPartition(), request.sequence());
        if (alreadyWritten.isPresent()) {
            return ProduceResponse.duplicate(alreadyWritten.get());   // idempotent retry
        }
        long baseOffset = log.append(request.batch());
        producerState.record(request.producerId(), request.topicPartition(), request.sequence(), baseOffset);
        return request.acks() == Acks.ALL
                ? awaitHighWatermark(log, baseOffset + request.batch().count() - 1)
                : ProduceResponse.accepted(baseOffset);
    }
}
```

The consumer side, showing the at-least-once contract and generation fencing:

```java
@Component
public class GroupedConsumer implements Runnable {

    private final BusClient bus;
    private final IdempotentConsumer idempotent;   // from Part IV ch.7
    private volatile int generation;

    @Override
    public void run() {
        Assignment assignment = bus.joinGroup(group, memberId);
        this.generation = assignment.generation();
        while (running) {
            FetchedRecords records = bus.fetch(assignment.partitions(), MAX_BYTES);
            for (var partition : records.byPartition()) {
                long lastProcessed = -1;
                for (EventEnvelope envelope : partition.records()) {
                    if (idempotent.consume(envelope, handler) == HandlerOutcome.RETRY) break;
                    lastProcessed = envelope.offset();
                }
                if (lastProcessed >= 0) {
                    // commit AFTER processing: at-least-once. Generation fences a stale owner.
                    bus.commit(group, partition.id(), lastProcessed + 1, generation);
                }
            }
        }
    }
}
```

Breaking out of the inner loop on `RETRY` rather than skipping is deliberate: within a partition, skipping a failed Event and committing past it would break the per-partition Ordering guarantee that Subscribers depend on.

## Database

Event bodies live in segment files on local disk. PostgreSQL holds only control-plane state — small, transactional, and queried thousands of times per second rather than millions.

```sql
CREATE TABLE topics (
    id                 UUID PRIMARY KEY,
    name               VARCHAR(255) NOT NULL UNIQUE,
    partition_count    INT          NOT NULL CHECK (partition_count > 0),
    replication_factor SMALLINT     NOT NULL CHECK (replication_factor BETWEEN 1 AND 5),
    retention_hours    INT          NOT NULL DEFAULT 168,
    cleanup_policy     VARCHAR(16)  NOT NULL DEFAULT 'DELETE',  -- DELETE | COMPACT
    status             VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',  -- ACTIVE | DELETING
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    deleted_at         TIMESTAMPTZ                              -- soft delete
);

CREATE TABLE partitions (
    topic_id       UUID     NOT NULL REFERENCES topics(id),
    partition_no   INT      NOT NULL,
    leader_broker  INT      NOT NULL,
    leader_epoch   INT      NOT NULL DEFAULT 0,
    isr            INT[]    NOT NULL,
    high_watermark BIGINT   NOT NULL DEFAULT 0,
    log_start_offset BIGINT NOT NULL DEFAULT 0,   -- advances as segments are deleted
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (topic_id, partition_no)
);

CREATE TABLE consumer_groups (
    id          UUID PRIMARY KEY,
    name        VARCHAR(255) NOT NULL UNIQUE,
    generation  INT          NOT NULL DEFAULT 0,
    status      VARCHAR(24)  NOT NULL DEFAULT 'EMPTY',  -- EMPTY|PREPARING_REBALANCE|ASSIGNING|STABLE|DEAD
    assignor    VARCHAR(32)  NOT NULL DEFAULT 'COOPERATIVE_STICKY',
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE group_members (
    group_id       UUID        NOT NULL REFERENCES consumer_groups(id) ON DELETE CASCADE,
    member_id      VARCHAR(128) NOT NULL,
    client_host    VARCHAR(128) NOT NULL,
    assigned        JSONB       NOT NULL DEFAULT '[]',   -- [{topic, partitions:[...]}]
    last_heartbeat TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (group_id, member_id)
);

CREATE TABLE consumer_offsets (
    group_id     UUID   NOT NULL REFERENCES consumer_groups(id) ON DELETE CASCADE,
    topic_id     UUID   NOT NULL REFERENCES topics(id),
    partition_no INT    NOT NULL,
    offset_value BIGINT NOT NULL,
    generation   INT    NOT NULL,
    committed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (group_id, topic_id, partition_no)
);

CREATE INDEX idx_members_stale   ON group_members(last_heartbeat);
CREATE INDEX idx_partitions_lead ON partitions(leader_broker);
```

Normalization notes. `isr` is a denormalized `INT[]` rather than a join table because it is read on every high-watermark evaluation and written as a whole set — a join table would add a round trip to the hottest control-plane read. `assigned` is `JSONB` because assignments are opaque to the database, replaced atomically per generation, and never queried by content. `consumer_offsets` is one row per `(group, partition)` updated in place, not an append log: history has no value once a newer offset is committed, and in-place update keeps the table small enough to stay entirely in cache.

The generation-fenced commit, expressed as a single guarded statement:

```sql
-- Rejects a stale owner: zero rows updated means the caller was fenced.
UPDATE consumer_offsets
   SET offset_value = :offset, generation = :generation, committed_at = now()
 WHERE group_id = :group AND topic_id = :topic AND partition_no = :partition
   AND generation <= :generation;

-- Lag per partition: the single most important operational query in the system.
SELECT t.name, p.partition_no, p.high_watermark - o.offset_value AS lag
  FROM consumer_offsets o
  JOIN partitions p ON p.topic_id = o.topic_id AND p.partition_no = o.partition_no
  JOIN topics t     ON t.id = o.topic_id
 WHERE o.group_id = :group
 ORDER BY lag DESC;

-- Members whose heartbeat expired: input to the rebalance trigger.
SELECT group_id, member_id FROM group_members
 WHERE last_heartbeat < now() - INTERVAL '45 seconds';
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Partition count | Few (cheap, ordered widely) | Many (parallel, more files) | Size for peak consumer parallelism plus headroom; partitions can be added but existing keys then rehash, breaking Ordering continuity |
| Replication factor | 2 | 3 | 3 with `min.insync.replicas=2` — RF 2 forces a choice between availability and durability on any single failure |
| `acks` | `1` (fast) | `all` (durable) | `all` for facts, `1` only for telemetry where loss is priced in |
| `fsync` per batch | Yes | Rely on replication | Rely on replication; per-batch `fsync` costs ~10× throughput to defend against correlated power loss |
| Offset storage | Internal compacted Topic | External database | Internal Topic at Kafka's scale; a database is simpler and adequate below ~10⁵ commits/s and is what this design uses |
| Rebalance protocol | Eager | Cooperative sticky | Cooperative — eager rebalance turns every deploy into a full-group Delivery pause |
| Commit mode | Auto-commit interval | Manual after processing | Manual; auto-commit silently converts the system to at-most-once on crash |
| Backpressure | Block Publishers | Let lag grow, alert, quota clients | Let lag grow — blocking Publishers propagates a consumer problem into the request path |
| Broker-side filtering | Support it | Reject it | Reject; per-Subscriber filtering breaks zero-copy fan-out and moves CPU to the least scalable tier |

Scaling levers, in the order they should be pulled: add partitions and consumers until the partition count is the ceiling; split hot keys with a composite partition key (`accountId#bucket`) where per-key Ordering is not required; add brokers and rebalance partition leadership to spread I/O; move cold segments to object storage (tiered storage) so retention is decoupled from local disk; add rack-aware replica placement before cross-AZ traffic cost dominates. Deliberately *not* on that list: a bigger JVM heap. Throughput here comes from the OS page cache and zero-copy, so an oversized heap makes garbage-collection pauses — and therefore rebalances — worse.

Extensions worth naming, each a small delta on this design: transactional writes across partitions (a transaction coordinator plus a control record marking commit, giving read-committed consumers), log compaction (retain the latest Event per key, turning a Topic into a replayable snapshot of current state), a schema registry enforcing payload compatibility at publish time, cross-cluster mirroring for disaster recovery with offset translation, and per-client quotas that throttle rather than reject.

## Interview Angle

- Lead with the three-piece decomposition — log, assignment, offset. Candidates who start with "we'd use Kafka" or with wire formats miss that the whole design is those three objects plus replication.
- The high watermark is the question that separates users of a broker from designers of one. Be able to say why a consumer must not read the leader's tail, and what the acknowledgment ordering must be.
- Expect "what happens when the leader dies with unreplicated data?" The complete answer names leader epoch, truncation, and the fact that losing those Events is correct because they were never acknowledged.
- Generation fencing on offset commit is the detail that shows real operational experience. Without it, a GC-paused consumer rewinds its group.
- Common wrong answer: "add more consumers to go faster." Beyond the partition count they sit idle, and adding partitions rehashes keys, which breaks per-key Ordering for in-flight work.

## Key Takeaways

- A distributed event bus is three objects: a replicated per-partition log, a group-to-partition assignment, and a committed offset per group per partition.
- The partition is simultaneously the unit of Ordering, parallelism, replication, and ownership — every capability and every limitation traces back to that.
- The high watermark exists so Subscribers never observe Events that could disappear; acknowledge to the Publisher only after it advances.
- Leader epochs plus truncation make leader failover safe; unacknowledged tail data is discarded by design.
- Generation numbers fence stale consumers out of offset commits, preventing a paused member from rewinding its group.
- Commit after processing for at-least-once, and pair the bus with idempotent consumers rather than claiming exactly-once at the broker.
- Separate the control plane (small, strongly consistent, in PostgreSQL) from the data plane (large, append-only, on disk with zero-copy reads).

## Further Reading

- Kafka design documentation: replication, the ISR protocol, and `KIP-101` on leader epochs and log truncation.
- `KIP-429`: incremental cooperative rebalancing, and the rationale for abandoning eager assignment.
- Jay Kreps, "The Log: What every software engineer should know about real-time data's unifying abstraction."
