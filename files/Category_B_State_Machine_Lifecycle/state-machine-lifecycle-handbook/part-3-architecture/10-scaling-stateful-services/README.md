# Scaling Stateful Services

> The service is stateless; the Context is not. Scaling a lifecycle system is the problem of deciding which Contexts may be handled anywhere, and which must be handled in exactly one place.

**Depends on:** [Part II — Context](../../part-2-domain-model/02-context/README.md), [Part II — Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Part II — Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Layered Architecture for Stateful Systems](../01-layered-architecture-for-stateful-systems/README.md), [Event-Driven State Transitions](../04-event-driven-state-transitions/README.md), [Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md), [Persistence Strategies](../07-persistence-strategies/README.md), [Timers and Scheduled Transitions](../08-timers-and-scheduled-transitions/README.md), [Caching State](../09-caching-state/README.md)
**Used by:** [Part IV — Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md), [Part IV — CAP Theorem and Consistency for Stateful Resources](../../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md), [Part VI — Traffic Light Controller](../../part-6-case-studies/02-traffic-light-controller/README.md), [Part VI — Elevator Control System](../../part-6-case-studies/07-elevator-control-system/README.md)

## Core Idea

"Stateful service" is almost always a misnomer. The service holds no state between requests; the Context's State lives in a database row, and any node can therefore evaluate any Trigger. That makes the default scaling story boring and excellent: run N stateless nodes, let [optimistic locking](../06-concurrency-control-for-transitions/README.md) resolve collisions, add nodes as traffic grows. The interesting engineering begins at the two places where that story fails — when a Transition's correctness spans *more than one Context*, and when a single Context is hotter than one database row can sustain.

## Concept

### The default: stateless nodes over a shared authoritative store

```mermaid
flowchart TD
    LB["Load balancer — no affinity required"] --> N1["Node 1"]
    LB --> N2["Node 2"]
    LB --> N3["Node N"]
    N1 --> PG[("Primary: trips, transition_log,<br/>pending_timer, outbox")]
    N2 --> PG
    N3 --> PG
    PG -.->|"streaming replication"| RR[("Read replicas —<br/>display path only")]
    N1 --> RR
    N2 --> RR
```

Nothing about the machine lives in a node. The Transition Table is an immutable in-process copy of shared configuration ([Chapter 9](../09-caching-state/README.md)); the Context's Status and `version` are read inside the transaction that will conditionally update them; timers are claimed with `FOR UPDATE SKIP LOCKED` so N pollers cooperate without coordination ([Chapter 8](../08-timers-and-scheduled-transitions/README.md)). Losing a node loses only in-flight requests, and clients retry with their idempotency keys.

The correct way to describe this architecture is not "stateless" but **single-writer-per-row, enforced by the database**. That is what makes it safe to route the rider's cancel to node 1 and the driver's complete to node 7 at the same instant: both attempt a conditional write against the same row, one wins, the other gets a `409`. The scaling limit is the database's write capacity for the aggregate as a whole, not any property of the service tier.

This default carries a very long way. A single well-tuned Postgres primary handles thousands of Transitions per second, each being one indexed row update plus one append. Most lifecycle systems never need anything else, and reaching for partitioned ownership before measuring is the most common over-engineering in this space.

### Where the default breaks

Four distinct failure modes, each with a different remedy. Diagnosing which one is actually present is most of the work.

| Symptom | Root cause | Remedy |
|---|---|---|
| `409` rate climbing on specific Contexts | Multiple writers contending on one hot row | Single-writer partition, or serialize Triggers through a per-Context queue |
| Transitions correct individually but violating a cross-Context rule | The invariant spans Contexts the row lock cannot see | Enlarge the aggregate: shard by coordination group |
| Total write throughput saturated | Aggregate volume exceeds one primary | Hash-shard by Context id; partition `transition_log` by time |
| Real-time deadlines missed | Network round trip in a hard-deadline control loop | Move the machine to the edge; backend becomes a lagging replica |

### Independent Contexts: shard by Context id

Two Trips never constrain each other. Trip 42 completing has no bearing on whether Trip 99 may start, so a Trip's entire evaluation touches exactly one Context row plus its log. This is the *embarrassingly parallel* case, and it scales by any partitioning function on `context_id`: Postgres hash partitions, separate database shards, Kafka partitions keyed on `context_id`, or consistent hashing across in-memory actors.

Sharding by `context_id` also delivers something valuable for free that [Chapter 4](../04-event-driven-state-transitions/README.md) needed: **per-Context ordering**. A broker that guarantees order within a partition, keyed on `context_id`, means `assignDriver` and `startTrip` for one Trip are consumed in publication order by a single consumer, eliminating the majority of reordering scenarios at the cost of capping that Context's throughput at one consumer. For a Trip — a handful of Transitions over 20 minutes — that cap is irrelevant.

The sharding key must be the **aggregate root's** id, not any convenient identifier. Sharding Trips by `driver_id` looks appealing for driver-centric queries and is wrong: a Transition would then need rows from two shards when a Trip is reassigned to a different driver, and the atomic conditional update that underpins everything becomes a distributed transaction.

### Interacting Contexts: shard by coordination group

A traffic light is the counterexample that matters. Its Transition `Red → Green` is only legal if the opposing light is currently `Red`. That Guard reads a row it does not write, which is precisely the class of invariant that row-level version checks cannot protect ([Chapter 6](../06-concurrency-control-for-transitions/README.md)). Two lights transitioning concurrently on two nodes can each observe the other as `Red` and both go `Green`.

The resolution is not a better lock; it is a correction to the aggregate boundary. The unit of consistency is the **intersection**, not the light. Once that is accepted, the intersection becomes the Context with the invariant, the individual lights become nested States within it ([Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md)), and its Transitions are phase changes that move several lights atomically.

```mermaid
stateDiagram-v2
    [*] --> NorthSouthGreen : startup [allLightsRed]
    NorthSouthGreen --> NorthSouthYellow : greenPhaseTimer [minGreenElapsed]
    NorthSouthYellow --> AllRedClearance : yellowPhaseTimer
    AllRedClearance --> EastWestGreen : clearanceTimer [noVehicleInBox]
    EastWestGreen --> EastWestYellow : greenPhaseTimer [minGreenElapsed]
    EastWestYellow --> AllRedClearance2 : yellowPhaseTimer
    AllRedClearance2 --> NorthSouthGreen : clearanceTimer [noVehicleInBox]
    NorthSouthGreen --> PreemptionAllRed : emergencyVehicle [approachIdentified]
    EastWestGreen --> PreemptionAllRed : emergencyVehicle [approachIdentified]
    PreemptionAllRed --> EmergencyApproachGreen : clearanceTimer
    EmergencyApproachGreen --> AllRedClearance : emergencyCleared [vehiclePassed]
```

The conflicting-green invariant is now structurally unrepresentable: there is no State in this machine in which two conflicting directions are Green, so no lock is required to prevent it. **The strongest concurrency control is an aggregate boundary that makes the illegal combination unnameable.** All Triggers for one intersection are then routed to one writer — one shard, one Kafka partition, one actor — and the intersection's throughput requirement (a phase change every few seconds) is trivially within one writer's capacity.

The same reasoning applies wherever Contexts interact: an elevator bank assigning a hall call across cars (the bank is the aggregate, the cars are nested), a seat map where adjacent-seat rules span seats, a warehouse where one picker may hold one bin. In each case the question is identical: *what is the smallest set of Contexts that must be decided together?* That set is the shard.

### Ownership, leases, and the fencing problem

Single-writer partitioning raises a question the shared-database default never had to answer: *who currently owns this shard?* A node that believes it owns intersection 17 while another node has taken over is a split brain, and both will happily transition the same machine.

The mechanism is a lease: ownership is claimed for a bounded duration and must be renewed. The subtlety is that a lease alone is insufficient, because a node can be paused — by a GC pause, a hypervisor stall, a network partition — past its lease expiry, wake up believing it still owns the shard, and issue a write. The write must therefore be **fenced**: every write carries the ownership epoch, and the store rejects writes from an epoch older than the current one.

In a system that already has a `version` column, the fence is nearly free — the conditional `UPDATE ... WHERE version = ?` rejects the stale owner's write for the same reason it rejects a concurrent request. This is the deep reason to keep the authoritative store transactional even when adopting partitioned in-memory ownership: the database remains the arbiter of last resort, so a partitioning bug degrades to a `409` rather than to divergent state. Ownership protocols, epochs, and the full split-brain analysis are developed in [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md).

### Scaling reads, and the replica trap

[Chapter 9](../09-caching-state/README.md) established that display reads and decision reads are different. That distinction is what makes read replicas safe: the display path may be served from a replica lagging by tens of milliseconds, while the decision path must read the primary inside its transaction. Routing all reads to replicas because "reads scale on replicas" reintroduces the stale-Guard bug with replication lag as the staleness source — and it is worse than a cache, because it looks like a correct database read.

Two guardrails. Make the replica-backed repository a *different type* from the primary-backed one, so a Guard cannot accidentally use it. And do not read-your-own-writes from a replica in the API layer: after a successful `POST /trips/{id}/start`, return the projection the write transaction already produced rather than re-reading, or a client will be shown the pre-Transition Status by a lagging replica immediately after being told the Transition succeeded.

### Data volume: the log is the growth driver

The Context table is bounded by the number of live and archived Contexts; the Transition Log grows without bound and is where the storage problem actually lives. Three measures, in order of value:

**Partition the log by time.** Retention becomes `DROP TABLE` on an old partition rather than a `DELETE` that fights the append-only rules from [Chapter 7](../07-persistence-strategies/README.md). Essential for cyclic machines — a vending machine logs thousands of Transitions per week forever, with no Terminal State to stop at.

**Archive Terminal Contexts.** Once a Context is Terminal, it is immutable and never again evaluated, so it can be moved out of the hot table. This keeps the live working set proportional to concurrent activity rather than to lifetime history, which is the difference between an index that fits in memory and one that does not.

**Hash-partition the Context table** when a single primary's write capacity is the binding constraint. This is last because it is the most operationally invasive and the least often necessary.

### The edge case: the machine belongs on the device

A vending machine's dispense sequence, an ATM's PIN-entry timeout, and a traffic light's yellow phase all have hard deadlines that a network round trip cannot honour. For these, the authoritative State machine runs **on the device**, and the backend holds a lagging replica for monitoring, reporting, and configuration — the inverse of the default arrangement.

```mermaid
flowchart TD
    subgraph EDGE["Edge — authoritative for real-time States"]
        D1["Device controller<br/>local machine + local log"]
        D2["Local durable store<br/>survives power loss"]
        D1 --> D2
    end
    subgraph CLOUD["Backend — authoritative for business States"]
        B1["Ingest: device Transition Log<br/>at-least-once, idempotent by trigger_id"]
        B2[("Fleet store: machine Status,<br/>inventory, telemetry")]
        B3["Config push: prices, phase plans"]
        B1 --> B2
        B3 -.->|"applied at a safe State only"| D1
    end
    D2 -->|"batched upload, may be offline for hours"| B1
```

Two rules make this workable. The device must be able to complete its lifecycle **while disconnected** — a vending machine that cannot dispense without the network is a broken vending machine — which means the local machine is authoritative and uploads are asynchronous. And configuration pushed down from the backend must only be applied when the device is in a safe State: changing a price mid-vend or a phase plan mid-Green is a Transition in disguise, and it needs a Guard exactly like any other.

Uploaded device Transitions arrive as at-least-once events with the device's `trigger_id` as the idempotency key, which is the [Chapter 4](../04-event-driven-state-transitions/README.md) consumer pipeline unchanged. Split ownership — where different States of one conceptual machine are authoritative in different places — is the hardest variant and is taken up in [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md).

### Deploying a changed machine while Contexts are mid-lifecycle

Scaling horizontally means running many versions of the code at once during a rolling deploy, and a machine definition that changed between versions is live in both. A Trip in `DriverAssigned` under definition v3 may receive its next Trigger on a node running v4.

The workable discipline has three parts. Make machine changes **additive within a deploy**: adding a State or a Transition is compatible; removing one is not, because in-flight Contexts may be sitting in it. Record `definition_version` on every Transition Log row, so history stays interpretable after the definition moves on. And retire a State in two deploys — first stop entering it, then, once no Context occupies it, remove it. The query that gates the second deploy is a `GROUP BY status` count, which is exactly why an explicit status column is worth having ([Chapter 3](../03-explicit-vs-implicit-modeling/README.md)).

## Model / Design

Sharding decisions for the seed domains, derived by asking what must be decided together:

| Domain | Unit of consistency | Shard key | Contexts interact? | Deployment |
|---|---|---|---|---|
| Trip | one Trip | `trip_id` | No | Stateless nodes, hash-sharded when volume demands |
| Order | one Order | `order_id` | No (inventory is a separate aggregate) | Stateless nodes |
| Vending Machine | one machine | `machine_id` | No | Machine authoritative at the edge; backend replica |
| Traffic Light | one **intersection** | `intersection_id` | **Yes** — conflicting greens | Local controller per intersection; corridor coordination advisory |
| Elevator | one **bank** | `bank_id` | **Yes** — hall call assignment | Single dispatcher per bank, hot standby |
| ATM session | one session | `session_id` | No; the *account* is a separate contended aggregate | Stateless nodes; account has its own control |

The recurring lesson is in the last row and the Order row: contention and coordination are properties of *an aggregate*, not of a system. The ATM session is uncontended and shards trivially; the bank account it debits is highly contended and belongs to a different aggregate with its own concurrency strategy. Choosing one scaling approach for "the ATM system" is the error.

### Growth path

```mermaid
flowchart TD
    S0["Start: N stateless nodes,<br/>one primary, optimistic locking"] --> Q1{"Cross-Context invariant<br/>a Guard must enforce?"}
    Q1 -->|Yes| G1["Enlarge the aggregate to the<br/>coordination group; single writer per group"]
    Q1 -->|No| Q2{"409 rate high on<br/>specific hot Contexts?"}
    Q2 -->|Yes| G2["Serialize per Context:<br/>partitioned queue or actor"]
    Q2 -->|No| Q3{"Primary write capacity<br/>saturated in aggregate?"}
    Q3 -->|Yes| G3["Hash-shard by context_id;<br/>partition transition_log by time"]
    Q3 -->|No| Q4{"Hard real-time deadline<br/>inside the control loop?"}
    Q4 -->|Yes| G4["Move the machine to the edge;<br/>backend becomes a lagging replica"]
    Q4 -->|No| G5["Do nothing. Measure again later."]
```

`G5` is a real outcome and the most frequently correct one. Every branch above trades operational simplicity for a specific constraint, and taking a branch that no measurement demanded leaves a system with the costs of distribution and none of the benefits.

### Capacity arithmetic worth doing out loud

One Transition is one conditional `UPDATE` plus one `INSERT`, in one transaction: on commodity hardware, roughly 1–3 ms of database work. A single primary at 30–40% write utilization therefore serves on the order of a few thousand Transitions per second, and a single *row* serves on the order of a few hundred per second before contention dominates — the round-trip latency sets the per-row ceiling.

Those two numbers answer most capacity questions immediately. A ride-hailing platform at 10,000 concurrent Trips with roughly six Transitions per Trip over 20 minutes needs about 50 Transitions per second: two orders of magnitude below the single-primary limit. Conversely, a Context that genuinely needs more than a few hundred Transitions per second is a modelling smell — a "global counter" or "the warehouse" masquerading as a single Context — and the fix is to split the aggregate, not to scale the writer.

## Code

Routing a Trigger to the owner of its coordination group. Note the shard key is derived from the **group**, not the individual Context:

```java
package com.handbook.statemachine.routing;

public interface ShardKeyResolver<T> {
    /** Returns the coordination group whose Triggers must be serialized together. */
    String coordinationKey(T triggerTarget);
}

@Component
class TripShardKeyResolver implements ShardKeyResolver<UUID> {
    @Override public String coordinationKey(UUID tripId) {
        return tripId.toString();                      // Trips are independent
    }
}

@Component
class TrafficLightShardKeyResolver implements ShardKeyResolver<UUID> {
    private final LightRegistry registry;
    @Override public String coordinationKey(UUID lightId) {
        return registry.intersectionOf(lightId).toString();   // the invariant spans the intersection
    }
}
```

Publishing Triggers with the coordination key as the partition key gives per-group ordering and single-consumer serialization in one move:

```java
@Component
class TriggerPublisher {

    private final KafkaTemplate<String, TriggerEnvelope> kafka;
    private final ShardKeyResolver<UUID> resolver;

    void publish(UUID contextId, TriggerEnvelope envelope) {
        // Partition key == coordination key: all Triggers for one intersection land on
        // one partition, consumed by one consumer, in order.
        kafka.send("triggers", resolver.coordinationKey(contextId), envelope);
    }
}
```

An ownership lease, with the epoch carried into the write so a paused owner cannot corrupt anything:

```java
@Component
class ShardOwnership {

    /** Claims or renews ownership. The returned epoch fences every subsequent write. */
    @Transactional
    public Optional<Long> acquire(String shardKey, String nodeId, Duration lease) {
        int claimed = jdbc.update("""
            INSERT INTO shard_lease (shard_key, owner_node, epoch, expires_at)
            VALUES (?, ?, 1, now() + ?::interval)
            ON CONFLICT (shard_key) DO UPDATE
               SET owner_node = EXCLUDED.owner_node,
                   epoch      = shard_lease.epoch +
                                CASE WHEN shard_lease.owner_node = EXCLUDED.owner_node THEN 0 ELSE 1 END,
                   expires_at = EXCLUDED.expires_at
             WHERE shard_lease.owner_node = EXCLUDED.owner_node
                OR shard_lease.expires_at < now()
            """, shardKey, nodeId, lease.toString());

        return claimed == 0 ? Optional.empty()
                            : Optional.of(currentEpoch(shardKey));
    }
}
```

The critical line is the `WHERE` clause on the upsert: ownership is only taken from another node once its lease has actually expired. And because every Transition still commits through `UPDATE trips SET ... WHERE id = ? AND version = ?`, a stale owner that survives all of this is rejected by the same predicate that rejects a concurrent request — the partitioning layer is an optimization, and the database remains the arbiter:

```java
@Service
class PartitionedTripService {

    @Transactional
    public TripView apply(UUID tripId, Trigger trigger, long ownershipEpoch) {
        if (!ownership.stillOwns(resolver.coordinationKey(tripId), ownershipEpoch)) {
            throw new ShardOwnershipLostException(tripId, ownershipEpoch);   // do not guess; fail
        }
        return tripService.apply(tripId, trigger);   // conditional UPDATE remains the real fence
    }
}
```

Read routing, typed so the two paths cannot be mixed up:

```java
/** Replica-backed. Display only — lags the primary. Deliberately does not extend TripWriteRepository. */
public interface TripReplicaRepository {
    @Transactional(readOnly = true, transactionManager = "replicaTransactionManager")
    Optional<TripProjection> findProjection(UUID id);
}
```

## Database

Hash partitioning the Context table, once one primary is genuinely the constraint:

```sql
CREATE TABLE trips (
    id                UUID        NOT NULL,
    status            VARCHAR(32) NOT NULL,
    version           BIGINT      NOT NULL DEFAULT 0,
    status_changed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (id)
) PARTITION BY HASH (id);

CREATE TABLE trips_p0 PARTITION OF trips FOR VALUES WITH (MODULUS 8, REMAINDER 0);
CREATE TABLE trips_p1 PARTITION OF trips FOR VALUES WITH (MODULUS 8, REMAINDER 1);
-- ... p2 .. p7
```

Hash on `id` rather than range on `created_at`, because Context writes are spread across the whole lifetime of live Contexts while a range-on-time scheme concentrates all inserts and most updates in the newest partition — the classic hot-partition mistake.

The Transition Log takes the opposite decision, because its access pattern is append-now, read-recent, drop-old:

```sql
CREATE TABLE transition_log (
    id            UUID        NOT NULL,
    context_id    UUID        NOT NULL,
    sequence_no   BIGINT      NOT NULL,
    from_status   VARCHAR(32),
    to_status     VARCHAR(32) NOT NULL,
    trigger       VARCHAR(64) NOT NULL,
    trigger_id    VARCHAR(128),
    actor         VARCHAR(128),
    definition_version INT    NOT NULL,          -- which machine definition decided this move
    metadata      JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (id, occurred_at),
    CONSTRAINT transition_log_seq_unique UNIQUE (context_id, sequence_no, occurred_at)
) PARTITION BY RANGE (occurred_at);

CREATE TABLE transition_log_2026_08 PARTITION OF transition_log
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

CREATE INDEX idx_transition_log_context ON transition_log (context_id, sequence_no DESC);
```

`definition_version` is what keeps a five-year-old log row meaningful after the machine has been reshaped three times: without it, a historical Transition can look illegal under today's definition and an auditor cannot tell a bug from an evolution.

Ownership leases, when partitioned writers are in play:

```sql
CREATE TABLE shard_lease (
    shard_key   VARCHAR(128) PRIMARY KEY,     -- coordination group, e.g. intersection id
    owner_node  VARCHAR(64)  NOT NULL,
    epoch       BIGINT       NOT NULL,        -- fencing token; increments on ownership change
    expires_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_shard_lease_expiry ON shard_lease (expires_at);
```

Archiving Terminal Contexts to keep the live working set small:

```sql
CREATE TABLE trips_archive (LIKE trips INCLUDING ALL);

-- Terminal Contexts are immutable, so the move is safe with no locking concerns
-- beyond the batch itself. Run continuously in small batches, never as one large job.
WITH moved AS (
    DELETE FROM trips
     WHERE status IN ('COMPLETED','CANCELLED','EXPIRED')
       AND status_changed_at < now() - INTERVAL '90 days'
       AND id IN (SELECT id FROM trips
                   WHERE status IN ('COMPLETED','CANCELLED','EXPIRED')
                   ORDER BY status_changed_at LIMIT 5000)
 RETURNING *
)
INSERT INTO trips_archive SELECT * FROM moved;
```

Two operational queries that decide whether any of the above is needed yet:

```sql
-- Live working set: what the hot index actually has to hold.
SELECT count(*) AS live_contexts
  FROM trips
 WHERE status NOT IN ('COMPLETED','CANCELLED','EXPIRED');

-- Hot Contexts: the ones that would benefit from serialization rather than optimistic retry.
SELECT context_id, count(*) AS transitions_per_min
  FROM transition_log
 WHERE occurred_at > now() - INTERVAL '1 minute'
 GROUP BY context_id
HAVING count(*) > 60
 ORDER BY 2 DESC;

-- Deploy gate: may this State be removed yet?
SELECT status, count(*) FROM trips GROUP BY status ORDER BY 2 DESC;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Service tier | sticky sessions / in-memory Contexts | stateless nodes over a shared store | Stateless. In-memory Contexts turn a node restart into data loss. |
| Default concurrency at scale | partitioned single-writer | optimistic locking on a shared primary | Optimistic locking until measured otherwise; it needs no ownership protocol. |
| Shard key | convenient query dimension (`driver_id`) | aggregate root / coordination group | Coordination group. A shard key that splits an invariant creates distributed transactions. |
| Interacting Contexts | distributed lock across Contexts | enlarge the aggregate, single writer | Enlarge the aggregate — make the illegal combination unnameable rather than merely locked. |
| Ownership safety | lease alone | lease + epoch fence + conditional write | All three. A paused owner outlives its lease and must be rejected at the write. |
| Read scaling | all reads from replicas | display from replicas, decisions from primary | Split, and enforce it with distinct repository types. |
| Read-your-own-writes | re-read after the write | return the write transaction's projection | Return the write's projection; a lagging replica contradicts the response just sent. |
| Context table partitioning | range on `created_at` | hash on `id` | Hash. Range-on-time concentrates all writes in the newest partition. |
| Transition Log partitioning | hash on `context_id` | range on `occurred_at` | Range on time. Retention becomes `DROP TABLE`, and the log is append-now/read-recent. |
| Terminal Contexts | keep in the hot table forever | archive after a retention window | Archive. Live working set should track concurrency, not lifetime history. |
| Real-time control loops | backend-driven | edge-authoritative, backend replica | Edge. A network stall must not stall a motor or hold a Green. |
| Machine changes during rolling deploy | remove States freely | additive-only, two-phase retirement, `definition_version` on every log row | Additive with two-phase retirement; in-flight Contexts occupy the State being deleted. |

## Interview Angle

- "How do you scale this?" invites a horizontal-scaling answer. The stronger opening is that the service is already stateless and the real question is whether any Guard reads a Context it does not write — which is the only thing that forces coordination.
- The traffic-light question ("two lights, both may go Green") is the discriminating one. Adding a distributed lock is the mediocre answer; redrawing the aggregate as the intersection so conflicting greens cannot be represented is the strong one.
- Ask for a shard key and why. `driver_id` or `city_id` for Trips sounds plausible and is wrong; naming the aggregate root and explaining that a Transition must touch exactly one shard is the expected reasoning.
- Ask what happens when a node is paused for 30 seconds while holding a shard lease. If the candidate does not reach fencing — an epoch, or the `version` predicate acting as one — they have a split-brain design.
- Ask whether reads can go to a replica. "Yes, reads scale on replicas" is a trap the candidate should split: display yes, Guard evaluation never, because replication lag is indistinguishable from a stale cache to a Guard.
- Ask for rough numbers. Candidates who can say "one Transition is one conditional update plus one append, so a primary does low thousands per second and a single row does low hundreds" convert the whole discussion from opinion to arithmetic — and can then conclude that most systems need no sharding at all.
- Volunteering that a rolling deploy runs two machine definitions simultaneously, and that States must be retired in two phases, signals operational experience that pure design answers do not.

## Key Takeaways

- The service tier is stateless and the Context is persisted; the default architecture is N identical nodes over one authoritative store, with optimistic locking as the arbiter. It scales further than most systems ever need.
- Coordination is only required when a Guard reads a Context it does not write. That single test separates the embarrassingly parallel case from the one needing a single writer.
- Shard by the coordination group — the smallest set of Contexts that must be decided together. For Trips and Orders that is the Context itself; for traffic lights it is the intersection, for elevators the bank.
- Enlarging the aggregate is stronger than locking: a machine in which conflicting greens have no State cannot exhibit them.
- Partitioned ownership needs a lease *and* an epoch fence, with the conditional write remaining the final arbiter, so a partitioning bug degrades to a `409` instead of divergent state.
- Serve display reads from replicas and decision reads from the primary, enforced by distinct repository types; replication lag is a stale Guard input in disguise.
- Hash-partition the Context table on `id`, range-partition the Transition Log on time, and archive Terminal Contexts so the live working set tracks concurrency rather than history.
- Hard real-time control belongs at the edge with the device authoritative and the backend holding a lagging replica; uploaded device Transitions are ordinary at-least-once events keyed by `trigger_id`.
- Rolling deploys run two machine definitions at once: keep changes additive, stamp `definition_version` on every Transition Log row, and retire a State only after a `GROUP BY status` shows it empty.
