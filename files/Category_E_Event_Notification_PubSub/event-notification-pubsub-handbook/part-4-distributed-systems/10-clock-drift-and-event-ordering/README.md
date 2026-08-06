# Clock Drift and Event Ordering

> Two Events, two nodes, two timestamps — and the earlier timestamp may belong to the later Event. Why wall clocks cannot order Events, and what to use instead.

**Depends on:** [Ordering Guarantees](../04-ordering-guarantees/README.md), [Failure Recovery and Idempotency](../07-failure-recovery-and-idempotency/README.md), [Backpressure and Load Shedding](../09-backpressure-and-load-shedding/README.md), [Event](../../part-2-domain-model/02-event/README.md)
**Used by:** [IoT Sensor Event Pipeline](../../part-6-case-studies/10-iot-sensor-event-pipeline/README.md), [Social Feed and Activity Notifications](../../part-6-case-studies/08-social-feed-and-activity-notifications/README.md), [Logging Framework](../../part-6-case-studies/01-logging-framework/README.md)

## Core Idea

A wall-clock timestamp records what a particular machine believed the time was — not when an Event happened relative to Events on other machines. NTP-synchronized clocks in a datacenter typically differ by single-digit milliseconds and occasionally by seconds; clocks on mobile devices and IoT sensors differ by minutes or years. Any correctness logic that compares timestamps from two different nodes is a latent bug. Ordering must come from causality (sequence numbers, logical clocks) or from a designated single writer — and where neither is available, Idempotency plus version guards replace the need for Ordering entirely.

## Concept

### Six ways wall clocks lie

| Failure | Magnitude | Consequence |
|---|---|---|
| NTP offset between nodes | 1–100 ms typical; seconds under NTP failure | Cross-node timestamp comparison inverts |
| NTP step correction | Arbitrary jump, forward or backward | `Instant.now()` can go *backwards* between two calls |
| Leap second smearing | ±1 s spread over hours | Timestamps compress or stretch; comparisons subtly wrong |
| VM live migration / suspend | Seconds to minutes | A pause during which the clock does not advance, then jumps |
| Untrusted client clocks | Minutes to years | Mobile/IoT devices with wrong timezones or dead RTC batteries |
| Container clock inheritance | Host's drift, invisibly | The application has no signal that its clock is wrong |

The step-correction case is the one that surprises engineers most: `Instant.now()` is not monotonic. Measuring a duration by subtracting two `Instant.now()` calls can yield a negative value. Java provides `System.nanoTime()` for durations precisely because wall time is unsuitable — but `nanoTime` is meaningless across processes, so it cannot order Events either.

### The concrete failure

```mermaid
sequenceDiagram
    participant N1 as Node A (clock +50ms fast)
    participant N2 as Node B (clock accurate)
    participant DB as Event store
    N1->>DB: OrderCreated  occurredAt = 10:00:00.100
    Note over N2: 20ms later in real time
    N2->>DB: OrderShipped  occurredAt = 10:00:00.070
    Note over DB: Sorted by occurredAt:<br/>Shipped appears BEFORE Created.
```

Two Notifications, sorted by timestamp for a Recipient's timeline: "your order shipped" precedes "your order was placed." The bug is not in the sort — it is in the belief that the timestamps were comparable.

This propagates into three places where it does real damage:

- **Feed and timeline ordering.** Activity feeds sorted by `occurredAt` display causally impossible sequences.
- **Deduplication windows.** A dedup window computed as `occurredAt + 24h` on a node whose clock is behind expires early; on a node ahead, it retains too long. Windows must be measured against the *processing* node's own clock, consistently, not against publisher timestamps.
- **Last-write-wins conflict resolution.** LWW keyed on wall-clock timestamps silently discards the newer write when the writing node's clock is behind. This is the classic Cassandra-style data-loss mode, and it is why the `applyIfNewer` pattern from [Chapter 4](../04-ordering-guarantees/README.md) uses a monotonic `version`, not a timestamp.

### Three timestamps, three purposes — never one field

Most Event schemas have a single `timestamp` field, and that ambiguity is the root cause. An Event envelope needs three distinct time fields:

| Field | Set by | Trustworthy for | Never use for |
|---|---|---|---|
| `occurredAt` | The Publisher (possibly a client device) | Display, business semantics ("sensor reading was taken at…") | Ordering, dedup windows, conflict resolution |
| `receivedAt` | The ingestion service (one trusted clock domain) | Cross-Publisher approximate ordering, SLA measurement, retention | Precise causality |
| `sequenceNo` | The broker/log, or a per-key sequence | Ordering, gap detection, resumption | Wall-clock reasoning |

`receivedAt` is the workhorse. Because it is stamped by a small set of ingestion nodes within one clock domain (a single datacenter with functioning NTP), its cross-Event error is bounded by a few milliseconds rather than being unbounded. That is good enough for display ordering and for retention decisions, and it is emphatically not good enough for correctness invariants.

The rule stated once: **display uses `occurredAt`, correctness uses `sequenceNo`, operations use `receivedAt`.**

Clamping untrusted client timestamps is also worth doing at the edge: if `occurredAt` differs from `receivedAt` by more than a tolerance, record both and flag the Event rather than silently trusting the device. A sensor reporting a 1970 timestamp should not be able to poison a time-partitioned table.

### Logical clocks: ordering derived from causality

Logical clocks abandon time and track causality instead.

**Lamport timestamps.** Each node keeps a counter. It increments on every local event, and on receiving a Message stamped `t`, sets `counter = max(counter, t) + 1`. The guarantee: if event *a* causally precedes *b*, then `L(a) < L(b)`. The limitation, and it is fundamental: `L(a) < L(b)` does *not* imply *a* precedes *b* — they may be concurrent. Lamport timestamps give a total order that is *consistent with* causality, but they cannot detect concurrency.

```mermaid
flowchart LR
    subgraph "Node A"
        A1["a1: L=1"] --> A2["a2: L=2"]
    end
    subgraph "Node B"
        B1["b1: L=1"] --> B2["b2: L=4"]
    end
    A2 -->|"message L=2"| B2
    Note["a1 and b1 both L=1: concurrent, but<br/>Lamport cannot tell you that."]
```

**Vector clocks.** Each node keeps a vector of counters, one per node. Comparing two vectors gives three outcomes rather than two: *a* before *b* (every component ≤, at least one <), *b* before *a*, or **concurrent** (neither dominates). Detecting concurrency is the entire added value — a system can then apply a domain-specific merge rather than silently picking one write.

The cost is real: vector size grows with the number of nodes, vectors must be stored with every version, and pruning entries for departed nodes is subtle. This is why vector clocks appear in Riak and Dynamo-style stores but essentially never in notification systems.

**Hybrid Logical Clocks (HLC).** The pragmatic synthesis: a timestamp of `(physicalTime, logicalCounter)` that tracks wall time closely (so it is human-interpretable and usable for range queries) while guaranteeing monotonicity and causality consistency. On each event, take `max(localPhysical, receivedPhysical)`; if the physical part did not advance, increment the counter. HLC is what CockroachDB and YugabyteDB use, and it is the right answer when both properties are needed. It is also 8–16 bytes, not a growing vector.

| Mechanism | Detects concurrency | Size | Human-readable | Practical for event systems |
|---|---|---|---|---|
| Wall clock | No | 8 B | Yes | Display only |
| Lamport | No | 8 B | No | Rarely — sequence numbers are simpler |
| Vector clock | Yes | O(nodes) | No | Only for multi-master data stores |
| HLC | No (orders concurrents arbitrarily but consistently) | 8–16 B | Yes | Yes, when cross-node ordering is genuinely required |
| Per-key sequence | Within the key only | 8 B | No | **The default choice** |

### Why per-key sequence numbers win in practice

A monotonic sequence per partition key, assigned by a single writer for that key, provides exactly the Ordering that [Chapter 4](../04-ordering-guarantees/README.md) established is the only scope worth paying for. It requires no clock, no vector, and no consensus — only that one writer owns each key at a time, which per-key partitioning already guarantees.

It also enables **gap detection**, which timestamps cannot provide at all: a Subscriber holding sequence 41 that receives 43 knows 42 is missing and can wait or fetch it. That single capability is worth more operationally than any amount of timestamp precision, because it turns silent loss into a detectable condition.

### Idempotency as a partial substitute for global Ordering

The pragmatic escape from all of this: much of what appears to require Ordering actually requires only *convergence*. Three techniques, in order of preference:

1. **Version-guarded writes.** `UPDATE ... WHERE version < :incomingVersion` makes reordered Deliveries safe with no clock and no Ordering guarantee. Correct for state-replacement Events.
2. **Idempotency keys.** With `(eventId, channel, recipientId)` dedup from [Chapter 7](../07-failure-recovery-and-idempotency/README.md), a redelivered Event is harmless regardless of when it arrives. Ordering ceases to be a safety property; it becomes a display concern.
3. **Commutative operations.** Model a counter as append-only rows summed on read, or as a CRDT counter, and arrival order stops mattering by construction.

Where these apply, the correct engineering answer is not "adopt vector clocks" — it is "make the operation order-insensitive and stop needing the ordering." Reserve real Ordering machinery for genuinely cumulative Events that cannot be made commutative.

```mermaid
flowchart TD
    Q1{Does the operation's result<br/>depend on arrival order?} -->|no| DONE[No ordering mechanism needed]
    Q1 -->|yes| Q2{Can it be made order-insensitive?}
    Q2 -->|"version guard / dedup key / commutative"| CONV[Convergent design.<br/>Idempotency replaces ordering]
    Q2 -->|no| Q3{Is one writer per key possible?}
    Q3 -->|yes| SEQ[Per-key sequence number.<br/>Default answer]
    Q3 -->|no| Q4{Must concurrency be detected,<br/>not just ordered?}
    Q4 -->|no| HLC[Hybrid Logical Clock]
    Q4 -->|yes| VC[Vector clocks. Accept the cost.]
```

## Model / Design

```mermaid
classDiagram
    class EventEnvelope {
        +UUID eventId
        +String partitionKey
        +long keySequence
        +Instant occurredAt
        +Instant receivedAt
        +long aggregateVersion
        +String producerId
    }
    class ClockSkewGuard {
        +Duration tolerance
        +Instant normalize(occurredAt, receivedAt)
        +boolean isSuspect(occurredAt, receivedAt)
    }
    EventEnvelope --> ClockSkewGuard : validated at ingest
```

`producerId` earns its place in the envelope: when a timeline looks impossible, the first diagnostic question is which producer stamped the offending Event, and skew is almost always traceable to one bad node or one bad device fleet.

## Code

Ingestion-time normalization — clamp untrusted timestamps, keep both values, and flag the suspect ones:

```java
package com.handbook.events.time;

@Component
public class ClockSkewGuard {

    private static final Duration TOLERANCE = Duration.ofMinutes(5);
    private final Clock clock;                       // injected: never call Instant.now() directly
    private final MeterRegistry metrics;

    public NormalizedTime normalize(Instant claimedOccurredAt, String producerId) {
        Instant receivedAt = clock.instant();
        if (claimedOccurredAt == null) {
            return new NormalizedTime(receivedAt, receivedAt, false);
        }
        Duration skew = Duration.between(claimedOccurredAt, receivedAt);
        boolean suspect = skew.abs().compareTo(TOLERANCE) > 0;
        if (suspect) {
            metrics.summary("event.clock.skew.ms", "producer", producerId)
                   .record(skew.toMillis());
            // future-dated timestamps are clamped; past-dated ones are kept but flagged
            Instant effective = skew.isNegative() ? receivedAt : claimedOccurredAt;
            return new NormalizedTime(effective, receivedAt, true);
        }
        return new NormalizedTime(claimedOccurredAt, receivedAt, false);
    }

    public record NormalizedTime(Instant occurredAt, Instant receivedAt, boolean skewSuspect) {}
}
```

The asymmetry is intentional. A future-dated `occurredAt` breaks time-range queries and sorts to the top of every feed forever, so it is clamped. A past-dated one is plausible (an offline mobile client syncing a day later) and is retained but flagged, because discarding it would lose real information.

Injecting `Clock` rather than calling `Instant.now()` is not merely a testability nicety here — it is what makes skew behavior deterministically testable, and this is code whose edge cases are otherwise untestable.

Per-key sequence assignment with gap detection on the Subscriber:

```java
@Service
public class SequenceAssigner {

    private final JdbcTemplate jdbc;

    /** One row per partition key; the UPDATE ... RETURNING is the serialization point. */
    public long nextSequence(String partitionKey) {
        return jdbc.queryForObject("""
            INSERT INTO key_sequences (partition_key, last_sequence)
            VALUES (?, 1)
            ON CONFLICT (partition_key) DO UPDATE
               SET last_sequence = key_sequences.last_sequence + 1
            RETURNING last_sequence
            """, Long.class, partitionKey);
    }
}
```

```java
@Component
public class GapDetectingConsumer {

    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();

    public HandlerOutcome consume(EventEnvelope envelope) {
        Long previous = lastSeen.get(envelope.partitionKey());
        long expected = previous == null ? envelope.keySequence() : previous + 1;

        if (envelope.keySequence() > expected) {
            // a gap: earlier Event is delayed or lost. Do not ack — let it be redelivered
            // after the missing one, or trigger a source replay from the outbox.
            gapReporter.report(envelope.partitionKey(), expected, envelope.keySequence());
            return HandlerOutcome.RETRY;
        }
        if (envelope.keySequence() < expected) {
            return HandlerOutcome.DONE;   // already processed: stale redelivery, ack and drop
        }
        lastSeen.put(envelope.partitionKey(), envelope.keySequence());
        return delegate.handle(envelope);
    }
}
```

`keySequence < expected` acking-and-dropping is dedup by sequence rather than by key — cheaper than a dedup table lookup and available for free once sequences exist. The `RETRY` on a gap is the interesting branch: it converts silent loss into bounded delay, and if the gap persists past the retry budget it becomes a DLQ entry with a precise diagnosis ("sequence 42 for key u9 never arrived") rather than an unexplained absence.

## Database

```sql
CREATE TABLE key_sequences (
    partition_key VARCHAR(128) PRIMARY KEY,
    last_sequence BIGINT      NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE events (
    id             UUID PRIMARY KEY,
    partition_key  VARCHAR(128) NOT NULL,
    key_sequence   BIGINT       NOT NULL,
    topic          VARCHAR(128) NOT NULL,
    producer_id    VARCHAR(64)  NOT NULL,
    occurred_at    TIMESTAMPTZ  NOT NULL,   -- producer-claimed; display only
    received_at    TIMESTAMPTZ  NOT NULL,   -- trusted clock domain; ops and retention
    skew_suspect   BOOLEAN      NOT NULL DEFAULT false,
    payload        JSONB        NOT NULL,
    UNIQUE (partition_key, key_sequence)
) PARTITION BY RANGE (received_at);
```

Partitioning by `received_at`, not `occurred_at`, is a deliberate choice with a concrete justification: a device reporting a 1970 or 2099 timestamp would otherwise require a partition to exist for that range, and a stream of bad timestamps would create partitions indefinitely. Retention and partition boundaries must be driven by a clock the system controls.

```sql
-- ordering for correctness: sequence, never timestamp
SELECT * FROM events
 WHERE partition_key = :key AND key_sequence > :lastProcessed
 ORDER BY key_sequence
 LIMIT 500;

-- skew observability: which producers have bad clocks?
SELECT producer_id,
       count(*) FILTER (WHERE skew_suspect) AS suspect_events,
       max(abs(extract(epoch FROM (received_at - occurred_at)))) AS worst_skew_seconds
  FROM events
 WHERE received_at > now() - INTERVAL '1 hour'
 GROUP BY producer_id
HAVING count(*) FILTER (WHERE skew_suspect) > 0
 ORDER BY worst_skew_seconds DESC;
```

The second query is the operational payoff of storing both timestamps: clock skew becomes a measured, attributable property of the fleet instead of an occasional inexplicable bug report about a feed in the wrong order.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Ordering key | `occurredAt` timestamp | Per-key sequence number | Sequence. Timestamps from different nodes are not comparable, and sequences additionally detect gaps. |
| Timestamp fields | One `timestamp` | `occurredAt` + `receivedAt` | Both. One field forces a choice between business meaning and operational trust. |
| Conflict resolution | LWW on wall clock | LWW on monotonic version | Version. Wall-clock LWW discards newer writes whenever the writer's clock is behind. |
| Cross-node causality | Vector clocks | HLC or per-key sequence | Per-key sequence unless concurrency detection is genuinely required; vector clocks cost O(nodes) forever. |
| Untrusted client timestamps | Trust them | Clamp future, flag past | Clamp and flag. Future-dated Events poison sorts and partitions permanently. |
| Table partitioning | By `occurred_at` | By `received_at` | `received_at`. Partition boundaries must depend on a clock the system controls. |
| Handling a detected gap | Ack and move on | Retry, then DLQ with diagnosis | Retry. A gap is the only cheap detector of silent loss; ignoring it wastes the signal. |
| Duration measurement | Two `Instant.now()` calls | `System.nanoTime()` | `nanoTime`. Wall clocks step backwards under NTP correction. |

## Interview Angle

- Stating plainly that timestamps from different nodes cannot be compared, and that this makes timestamp-sorted feeds incorrect rather than merely imprecise, is the core signal.
- Proposing three time fields with three distinct purposes is a design-level answer that very few candidates give.
- Mention vector clocks to show the concept is known, then explain why a per-key sequence is the right choice for a notification system. Reaching for vector clocks as the answer is over-engineering.
- Expect "how do you know an Event was lost?" Sequence-number gap detection is the answer; timestamps cannot detect absence at all.
- Volunteering that `Instant.now()` is non-monotonic and that NTP can step the clock backwards is a concrete detail interviewers remember.
- Common wrong answer: "we'll sort by timestamp on the consumer." Requires unbounded buffering, still compares incomparable values, and delays every Delivery by the buffer window.

## Key Takeaways

- Wall-clock timestamps record one machine's belief about time; comparing them across nodes is a bug, not an approximation.
- Carry three time values: `occurredAt` for display, `receivedAt` for operations, `keySequence` for correctness.
- Wall-clock last-write-wins silently discards newer writes; guard writes with a monotonic version instead.
- Per-key sequence numbers are the default cross-node ordering mechanism and uniquely enable gap detection, turning silent loss into a detectable, diagnosable condition.
- Vector clocks are the only mechanism that detects concurrency, and they cost O(nodes) storage forever — justified in multi-master stores, essentially never in notification systems. HLC is the pragmatic middle.
- Most apparent Ordering requirements dissolve into convergence requirements: version guards, idempotency keys, and commutative operations remove the need for Ordering rather than satisfying it.
- Clamp future-dated client timestamps, flag past-dated ones, partition tables by `received_at`, and inject `Clock` so skew handling is testable.

## Further Reading

- Leslie Lamport, "Time, Clocks, and the Ordering of Events in a Distributed System" (1978) — the origin of logical clocks.
- Kulkarni et al., "Logical Physical Clocks and Consistent Snapshots in Globally Distributed Databases" — the HLC paper.
- Kleppmann, *Designing Data-Intensive Applications*, Ch. 8 — "Unreliable Clocks", including the timestamp-LWW data-loss analysis.
