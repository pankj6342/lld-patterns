# Event Sourcing for State History

> Promoting the Transition Log from audit trail to authority: the current State becomes a derived value, "what was the Status at time T" becomes answerable, and snapshots stop replay from getting slower every day.

**Depends on:** [Part II — Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Part III — Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md), [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md), [Optimistic Locking with Version Columns](../02-optimistic-locking-with-version-columns/README.md)
**Used by:** [Saga as a Distributed State Machine](../06-saga-as-a-distributed-state-machine/README.md), [CAP Theorem and Consistency for Stateful Resources](../07-cap-theorem-and-consistency-for-stateful-resources/README.md), [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md), [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md)

## Core Idea

In the snapshot model, the `status` column is the truth and the Transition Log is a record kept alongside it. Event sourcing inverts that: the ordered Transition Log is the only durable truth, and the current State is computed by folding the log. This makes history exact rather than best-effort, makes temporal queries trivial rather than impossible, and makes new read models rebuildable from scratch — at the cost of replay latency, which snapshots bound.

## Concept

### The inversion, stated precisely

```mermaid
flowchart LR
    subgraph SNAP["Snapshot model — Part III default"]
        S1["trips.status = COMPLETED"] --> S2["authority"]
        S3["transition_log rows"] --> S4["derived, for humans"]
    end
    subgraph ES["Event-sourced model"]
        E1["transition_log rows"] --> E2["authority"]
        E3["trips.status = COMPLETED"] --> E4["derived projection,<br/>rebuildable, disposable"]
    end
```

Two consequences follow immediately and are the reason to consider the model at all.

**The log cannot disagree with the Status, because the Status is not stored independently.** [Part II](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) required the Context row and the log row to be written in one transaction precisely because two independent copies of the truth can diverge. Event sourcing removes the second copy from the authority, so divergence is not a failure mode — a stale projection is a lag problem, recoverable by replay, not a corruption problem.

**The Status column becomes disposable.** It can be dropped, rebuilt with different logic, or duplicated into several differently-shaped read models. A bug in the projection is fixed by deploying corrected code and replaying, not by writing a migration that guesses what the correct values should have been.

### What is stored: Transitions, not commands

The log stores what *happened*, in the past tense, after the Guard passed. It does not store what was *asked for*.

```
-- Correct: a Transition that occurred
{seq: 4, from: IN_PROGRESS, to: COMPLETED, trigger: COMPLETE, triggerId: "k1",
 occurredAt: "2026-08-05T14:02:31Z", actor: "driver:88", metadata: {fareMinorUnits: 184000}}

-- Wrong: a request that may have been rejected
{seq: 4, command: "completeTrip", requestedBy: "driver:88"}
```

The distinction matters because replay must be deterministic and must not re-run Guards. If the log stored commands, rebuilding State would mean re-evaluating every Guard against data that no longer exists in its historical form — the driver's location three days ago, the account balance before six other transactions. Storing outcomes makes replay a pure fold over immutable facts: `apply(state, entry) -> state`, with no I/O and no decisions.

The corollary is a hard rule: **rejected Triggers never enter the Transition Log.** An Invalid Transition or a failed Guard is recorded in a separate `guard_violations` table, because putting it in the log would make replay conditional and would let a rejection be mistaken for a fact.

The `metadata` field is what makes the log self-sufficient. The fare must be recorded on the Transition into `COMPLETED`, because the pricing strategy that computed it may be replaced next quarter, and replay must reproduce the original number, not today's. This is the state-machine form of a rule that recurs everywhere in event-sourced design: **an entry must carry every value derived from mutable external data at the time it was written.**

### Rebuilding State by folding

```mermaid
sequenceDiagram
    autonumber
    participant R as TripReplayer
    participant DB as transition_log
    participant F as Fold function

    R->>DB: SELECT * WHERE context_id=42 ORDER BY sequence_no
    DB-->>R: seq 1..6
    R->>F: apply(∅, seq1 REQUESTED)
    F-->>R: Requested{riderId}
    R->>F: apply(·, seq2 DRIVER_ASSIGNED)
    F-->>R: DriverAssigned{driverId:88}
    R->>F: apply(·, seq3 IN_PROGRESS)
    F-->>R: InProgress{startedAt}
    R->>F: apply(·, seq4 COMPLETED)
    F-->>R: Completed{fare:184000}
    Note over R: Current State is the fold's<br/>final value. No status column read.
```

The fold has three properties worth naming because violating any of them breaks the model. It is **pure** — no repository calls, no clock reads, no random values inside the fold. It is **total** over the log's schema versions — a fold that throws on a six-month-old entry shape cannot replay history, which is why entries carry a schema version. And it is **order-dependent only on `sequence_no`** — never on `occurred_at`, because wall clocks are not monotonic and [drift](../10-clock-driven-transitions-and-drift/README.md) will reorder entries that were written correctly.

### Snapshots: bounding replay cost

Replay is O(number of Transitions). A Trip with six Transitions replays in microseconds. A vending machine with no Terminal State, transitioning every few seconds for three years, has tens of millions of entries — and replaying them to answer "is the machine idle?" is absurd.

A snapshot is a materialized fold result at a known sequence number. Replay then loads the latest snapshot and folds only entries after it.

```mermaid
flowchart LR
    SN["Snapshot at seq 8,400,000<br/>status=Idle, balance=0"] --> F["Fold entries<br/>8,400,001 .. 8,400,127"]
    F --> CUR["Current State"]
    L1["Entries 1 .. 8,400,000"] -.->|"never read again<br/>unless auditing"| SN
```

Four design decisions govern snapshots.

**Snapshots are a cache, never the authority.** A snapshot must be reconstructible by replaying from zero. If a snapshot contains information not derivable from the log, the log is incomplete and the model is broken. The test: deleting every snapshot must be safe, only slow.

**Snapshot every N Transitions, not every N minutes.** Replay cost is proportional to entries since the last snapshot, so the trigger should be entry count. `N` between 100 and 1,000 is typical: replaying 500 pure fold steps is sub-millisecond, and snapshot writes stay at 0.2% of write volume.

**Snapshots are versioned by fold logic, not only by sequence.** When the fold changes shape — a new field, a corrected computation — every existing snapshot is invalid. A `fold_version` column on the snapshot lets the loader ignore snapshots produced by older logic and fall back to full replay, rather than silently deserializing a stale shape.

**Keep more than one snapshot per Context.** Retaining the last few, plus periodic milestones, supports temporal queries near those points without replaying from zero, and protects against a corrupt latest snapshot.

### Temporal queries: the capability that justifies the model

"What was this Trip's Status at 14:02?" is unanswerable in the snapshot model — the column holds only now. In the event-sourced model it is a `WHERE` clause.

```sql
-- The Status as of a point in time: the last Transition at or before T.
SELECT to_status
  FROM transition_log
 WHERE context_id = :id AND occurred_at <= :asOf
 ORDER BY sequence_no DESC
 LIMIT 1;
```

Three families of question this unlocks, and they are the ones that get asked in incident reviews and disputes:

| Question | Query shape |
|---|---|
| What was the Status at time T? | Last entry with `occurred_at <= T` |
| How long did this Context spend in each State? | `lead(occurred_at) - occurred_at` windowed per entry |
| How many Contexts were in `IN_PROGRESS` at T? | Entries `<= T` grouped per Context, latest per Context, filtered |
| Which Contexts ever passed through `PENDING_REVIEW`? | `EXISTS` on `to_status` — impossible from a snapshot |
| What did the machine believe when it made this decision? | Fold up to the deciding entry's sequence |

The last one is the reason regulated domains adopt event sourcing regardless of its costs. A dispute over an ATM withdrawal or an insurance claim decision is a question about what the system knew *then*, and a snapshot model can only report what it knows *now*.

State-duration analytics are worth showing because they are the most commonly requested and the query is not obvious:

```sql
-- Time spent in each State, per Context, with the current State still open.
SELECT context_id,
       to_status AS status,
       occurred_at AS entered_at,
       lead(occurred_at) OVER (PARTITION BY context_id ORDER BY sequence_no) AS left_at,
       coalesce(lead(occurred_at) OVER (PARTITION BY context_id ORDER BY sequence_no), now())
           - occurred_at AS duration
  FROM transition_log
 WHERE context_id = :id
 ORDER BY sequence_no;
```

### Projections and why the `status` column stays

Dropping the `status` column would be ideologically pure and operationally miserable: "show me all `IN_PROGRESS` Trips for driver 88" would require folding every Trip. So the column stays — as a **projection**, maintained by a projector that consumes the log.

```mermaid
flowchart TD
    W["Transition committed:<br/>append to transition_log"] --> P1["Projector: trips.status"]
    W --> P2["Projector: driver_active_trips"]
    W --> P3["Projector: analytics warehouse"]
    P1 --> Q1["Operational queries<br/>by status"]
    P2 --> Q2["Driver app dashboard"]
    P3 --> Q3["State-duration reporting"]
    W --> A["Authority: the log"]
```

Projections come in two flavours, and choosing between them is the main practical decision in an event-sourced state machine.

**Inline (synchronous) projection.** The `status` column is updated in the same transaction that appends the log entry. The projection is never stale, reads are strongly consistent, and the model degenerates into "snapshot plus authoritative log" — which is the right default for the primary Context table. The event-sourced benefits (exact history, temporal queries, rebuildability) are all retained; only the "read models are eventually consistent" tax is avoided.

**Asynchronous projection.** A separate consumer tails the log and updates read models. Necessary for cross-Context and cross-service read models, and for anything in a different datastore. Introduces lag, which must be measured and bounded, and requires the projector to be idempotent because it will see entries more than once.

Position: project the Context's own `status` inline; project everything else asynchronously. Making the primary Context table eventually consistent with its own log is a self-inflicted wound — the Guard in the next Transition needs to read the current Status, and reading it from a lagging projection reintroduces the [stale-Guard race](../01-race-conditions-on-concurrent-transitions/README.md) that Part IV opened with.

An asynchronous projector's idempotency comes free from the sequence number: record the last applied `sequence_no` per Context and skip anything at or below it. This is the same discipline as [Chapter 9](../09-out-of-order-and-duplicate-event-handling/README.md), applied to projections rather than Triggers.

### Where the version column fits

With the log as authority, the natural concurrency-control token is the sequence number, not a separate `version`: appending entry `N+1` is only valid if the last entry is `N`. The `UNIQUE (context_id, sequence_no)` constraint from Part II becomes the optimistic lock — the second concurrent appender violates it and retries, exactly as in [Chapter 2](../02-optimistic-locking-with-version-columns/README.md).

```sql
-- The append IS the claim. Expected sequence comes from the fold that produced the decision.
INSERT INTO transition_log
       (id, context_id, sequence_no, from_status, to_status, trigger, trigger_id,
        schema_version, metadata, occurred_at)
VALUES (:id, :contextId, :expectedSeq + 1, :from, :to, :trigger, :triggerId,
        1, :metadata, :occurredAt);
-- Unique violation on (context_id, sequence_no) == concurrent appender won.
```

This is cleaner than the snapshot model's dual `(status, version)` predicate, and it is one of event sourcing's understated practical wins: there is exactly one concurrency-control mechanism, and it is a constraint the database enforces whether or not the application remembers to.

### The costs, without softening

**Every read is a fold or a projection read.** Ad-hoc queries against a log require window functions and are slower and harder to write than `WHERE status = 'X'`.

**Schema evolution is permanent.** A snapshot model migrates its rows and forgets the old shape. An event-sourced log holds entries in every shape ever written, forever, and the fold must handle all of them. Upcasting (transforming old entries into the current shape at read time) is the standard mitigation and is real, ongoing work.

**Deleting data is hard.** GDPR erasure against an append-only log requires crypto-shredding (encrypt personal fields with a per-subject key, destroy the key) or log rewriting, which contradicts immutability. This must be designed in from the start; retrofitting it is expensive.

**Debugging requires tooling.** Answering "why is this Context in this State?" means reading a log, not a row. Without a viewer that renders a Context's history and its fold, support teams cannot self-serve.

**The team must understand it.** Event sourcing fails most often for social reasons: one engineer builds it, others write code that reads projections as if they were authoritative, and the invariants erode.

## Model / Design

```mermaid
classDiagram
    class TransitionLogEntry {
        <<immutable fact>>
        +UUID id
        +UUID contextId
        +long sequenceNo
        +Status fromStatus
        +Status toStatus
        +TriggerType trigger
        +String triggerId
        +int schemaVersion
        +Map metadata
        +Instant occurredAt
    }
    class StateFold~S~ {
        <<pure function>>
        +S empty()
        +S apply(S current, TransitionLogEntry entry)
        +int foldVersion()
    }
    class ContextSnapshot~S~ {
        +UUID contextId
        +long atSequenceNo
        +int foldVersion
        +S state
        +Instant createdAt
    }
    class EventSourcedRepository~S~ {
        +S load(UUID contextId)
        +S loadAsOf(UUID contextId, Instant t)
        +long append(UUID contextId, long expectedSeq, TransitionLogEntry e)
    }
    class Projector {
        +void project(TransitionLogEntry e)
        +long lastAppliedSequence(UUID contextId)
    }
    EventSourcedRepository ..> StateFold : folds with
    EventSourcedRepository ..> ContextSnapshot : reads/writes
    EventSourcedRepository ..> TransitionLogEntry : appends
    Projector ..> TransitionLogEntry : consumes
```

### The load path

```mermaid
flowchart TD
    L["load(contextId)"] --> S["Latest snapshot with<br/>foldVersion = current?"]
    S -->|found| F1["state = snapshot.state<br/>fromSeq = snapshot.atSequenceNo + 1"]
    S -->|none| F2["state = fold.empty()<br/>fromSeq = 1"]
    F1 --> R["Read entries >= fromSeq<br/>ORDER BY sequence_no"]
    F2 --> R
    R --> FO["Fold entries into state"]
    FO --> N{"entries folded > snapshotEvery?"}
    N -->|yes| W["Write new snapshot<br/>(async, best effort)"]
    N -->|no| D["Return state + lastSequenceNo"]
    W --> D
```

Snapshot writing is best-effort and asynchronous: a failed snapshot write must never fail the read, because the snapshot is a cache.

### Choosing the model

| Signal | Snapshot model | Event-sourced |
|---|---|---|
| History is legally required | Log alongside is enough | Yes — log is the authority |
| "State at time T" is a product feature | Painful | Natural |
| Transitions per Context | Any | Bounded, or snapshotted |
| Read models needed | One | Several, differently shaped |
| Team familiarity | Universal | Must be deliberate |
| GDPR erasure required | Straightforward | Needs crypto-shredding designed in |
| Debugging by support staff | Read the row | Needs a history viewer |
| Retrofitting a new read model | Backfill migration guessing history | Replay — correct by construction |

Position: adopt event sourcing when exact history is a *requirement* rather than a nicety — financial, medical, regulated, or dispute-prone lifecycles — or when several materially different read models must be derived from the same lifecycle. For a Trip or an Order in a system with no regulatory obligation, the Part III snapshot model plus an inline-projected `status` and a complete Transition Log delivers most of the benefit at a fraction of the cost. That hybrid is what most mature systems actually run, and calling it "event sourcing lite" is fair.

## Code

The fold, as a pure function over a sealed State hierarchy:

```java
package com.handbook.statemachine.eventsourcing;

public sealed interface TripState {
    record Requested(UUID riderId, Instant requestedAt) implements TripState {}
    record DriverAssigned(UUID riderId, UUID driverId, Instant assignedAt) implements TripState {}
    record InProgress(UUID riderId, UUID driverId, Instant startedAt) implements TripState {}
    record Completed(UUID riderId, UUID driverId, long fareMinorUnits, Instant completedAt)
            implements TripState {}
    record Cancelled(UUID riderId, String reason, Instant cancelledAt) implements TripState {}
    record Absent() implements TripState {}          // the empty fold value
}
```

```java
@Component
public class TripFold implements StateFold<TripState> {

    private static final int FOLD_VERSION = 3;

    @Override public TripState empty() { return new TripState.Absent(); }
    @Override public int foldVersion() { return FOLD_VERSION; }

    /**
     * Pure. No repository, no clock, no randomness — replay must be deterministic.
     * Exhaustive over (current State, entry.toStatus): an added State fails to compile.
     */
    @Override
    public TripState apply(TripState current, TransitionLogEntry e) {
        return switch (current) {
            case TripState.Absent a -> switch (e.toStatus()) {
                case REQUESTED -> new TripState.Requested(e.uuidMeta("riderId"), e.occurredAt());
                default -> throw new CorruptTransitionLogException(e, "first entry must be REQUESTED");
            };
            case TripState.Requested r -> switch (e.toStatus()) {
                case DRIVER_ASSIGNED -> new TripState.DriverAssigned(
                        r.riderId(), e.uuidMeta("driverId"), e.occurredAt());
                case CANCELLED -> new TripState.Cancelled(
                        r.riderId(), e.stringMeta("reason"), e.occurredAt());
                default -> throw new CorruptTransitionLogException(e, r.toString());
            };
            case TripState.DriverAssigned d -> switch (e.toStatus()) {
                case IN_PROGRESS -> new TripState.InProgress(d.riderId(), d.driverId(), e.occurredAt());
                case REQUESTED   -> new TripState.Requested(d.riderId(), e.occurredAt());  // reassignment
                case CANCELLED   -> new TripState.Cancelled(
                        d.riderId(), e.stringMeta("reason"), e.occurredAt());
                default -> throw new CorruptTransitionLogException(e, d.toString());
            };
            case TripState.InProgress p -> switch (e.toStatus()) {
                // Fare is read from metadata, never recomputed — the pricing strategy has changed.
                case COMPLETED -> new TripState.Completed(
                        p.riderId(), p.driverId(), e.longMeta("fareMinorUnits"), e.occurredAt());
                case CANCELLED -> new TripState.Cancelled(
                        p.riderId(), e.stringMeta("reason"), e.occurredAt());
                default -> throw new CorruptTransitionLogException(e, p.toString());
            };
            // Terminal States absorb nothing further.
            case TripState.Completed c -> throw new CorruptTransitionLogException(e, "terminal");
            case TripState.Cancelled c -> throw new CorruptTransitionLogException(e, "terminal");
        };
    }
}
```

The repository, with snapshot-accelerated load and as-of load:

```java
@Repository
@RequiredArgsConstructor
public class EventSourcedTripRepository {

    private static final int SNAPSHOT_EVERY = 200;

    private final TransitionLogRepository log;
    private final SnapshotRepository snapshots;
    private final TripFold fold;

    public LoadedContext<TripState> load(UUID contextId) {
        var snapshot = snapshots.findLatest(contextId, fold.foldVersion());
        TripState state = snapshot.map(ContextSnapshot::state).orElseGet(fold::empty);
        long fromSeq = snapshot.map(s -> s.atSequenceNo() + 1).orElse(1L);

        List<TransitionLogEntry> tail = log.findFrom(contextId, fromSeq);
        for (TransitionLogEntry e : tail) {
            state = fold.apply(state, e);
        }
        long lastSeq = tail.isEmpty() ? fromSeq - 1 : tail.getLast().sequenceNo();

        if (tail.size() >= SNAPSHOT_EVERY) {
            snapshots.writeAsync(contextId, lastSeq, fold.foldVersion(), state);
        }
        return new LoadedContext<>(state, lastSeq);
    }

    /** Temporal query: the State as the system knew it at {@code asOf}. */
    public TripState loadAsOf(UUID contextId, Instant asOf) {
        TripState state = fold.empty();
        for (TransitionLogEntry e : log.findUntil(contextId, asOf)) {
            state = fold.apply(state, e);
        }
        return state;
    }

    /** The append is the optimistic lock: unique (context_id, sequence_no). */
    @Transactional
    public long append(UUID contextId, long expectedLastSeq, TransitionLogEntry entry) {
        try {
            return log.insertAt(contextId, expectedLastSeq + 1, entry);
        } catch (DuplicateKeyException e) {
            throw new ConcurrentTransitionException(contextId, entry.trigger(), expectedLastSeq);
        }
    }
}
```

The Transition, now expressed against the log:

```java
@Service
@RequiredArgsConstructor
public class EventSourcedTripService {

    private final EventSourcedTripRepository repository;
    private final OptimisticTransitionExecutor executor;   // retry loop from Chapter 2
    private final PricingStrategy pricing;
    private final StatusProjector projector;
    private final OutboxRepository outbox;
    private final Clock clock;

    public TripState complete(Trigger trigger) {
        return executor.execute(trigger.contextId(), () -> {
            LoadedContext<TripState> loaded = repository.load(trigger.contextId());

            // Guards run against the folded State — outside the fold, before the append.
            if (!(loaded.state() instanceof TripState.InProgress p)) {
                throw new InvalidTransitionException(loaded.state(), trigger.type());
            }

            // Derived values are computed NOW and recorded in metadata, so replay is stable.
            long fare = pricing.calculateFare(p);
            Instant now = clock.instant();

            long seq = repository.append(trigger.contextId(), loaded.lastSequenceNo(),
                    TransitionLogEntry.builder()
                            .contextId(trigger.contextId())
                            .fromStatus(TripStatus.IN_PROGRESS)
                            .toStatus(TripStatus.COMPLETED)
                            .trigger(trigger.type())
                            .triggerId(trigger.idempotencyKey())
                            .schemaVersion(1)
                            .metadata(Map.of("fareMinorUnits", fare))
                            .occurredAt(now)
                            .build());

            projector.projectInline(trigger.contextId(), TripStatus.COMPLETED, seq);
            outbox.enqueue(OutboxEntry.pending(trigger.contextId(), "CHARGE_FARE",
                    trigger.actionKey("CHARGE_FARE"), Map.of("amount", fare)));

            return new TripState.Completed(p.riderId(), p.driverId(), fare, now);
        });
    }
}
```

The asynchronous projector, idempotent by sequence number:

```java
@Component
@RequiredArgsConstructor
class DriverActiveTripsProjector implements Projector {

    private final JdbcTemplate jdbc;

    @Override
    @Transactional
    public void project(TransitionLogEntry e) {
        // Skip anything already applied — projectors see entries more than once.
        int applied = jdbc.update("""
                UPDATE projection_offset SET last_sequence_no = ?
                 WHERE projection = 'driver_active_trips' AND context_id = ?
                   AND last_sequence_no < ?
                """, e.sequenceNo(), e.contextId(), e.sequenceNo());
        if (applied == 0) return;

        switch (e.toStatus()) {
            case IN_PROGRESS -> jdbc.update(
                    "INSERT INTO driver_active_trips (driver_id, trip_id) VALUES (?, ?)"
                            + " ON CONFLICT DO NOTHING",
                    e.uuidMeta("driverId"), e.contextId());
            case COMPLETED, CANCELLED -> jdbc.update(
                    "DELETE FROM driver_active_trips WHERE trip_id = ?", e.contextId());
            default -> { /* no effect on this projection */ }
        }
    }
}
```

## Database

```sql
CREATE TABLE transition_log (
    id             UUID        NOT NULL,
    context_id     UUID        NOT NULL,
    context_type   VARCHAR(64) NOT NULL,
    sequence_no    BIGINT      NOT NULL,
    from_status    VARCHAR(32),                       -- null for the first entry
    to_status      VARCHAR(32) NOT NULL,
    trigger        VARCHAR(64) NOT NULL,
    trigger_id     VARCHAR(200),                      -- the Trigger's idempotency key
    schema_version INT         NOT NULL DEFAULT 1,
    actor          VARCHAR(128),
    metadata       JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at    TIMESTAMPTZ NOT NULL,
    recorded_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (context_id, sequence_no)
);

-- Immutability enforced by the database, not by convention.
REVOKE UPDATE, DELETE ON transition_log FROM application_role;

-- Replay path.
CREATE INDEX idx_log_replay ON transition_log (context_id, sequence_no);
-- Temporal path.
CREATE INDEX idx_log_asof ON transition_log (context_id, occurred_at DESC);
-- Async projector tail.
CREATE INDEX idx_log_recorded ON transition_log (recorded_at, context_id);
-- "Which Contexts ever entered this State?" — impossible without the log.
CREATE INDEX idx_log_to_status ON transition_log (to_status, occurred_at DESC);
```

`PRIMARY KEY (context_id, sequence_no)` is both the replay ordering guarantee and the optimistic lock. `REVOKE UPDATE, DELETE` is the cheapest possible enforcement of immutability and should be considered mandatory in an event-sourced schema — a log that the application can rewrite is not an authority.

```sql
CREATE TABLE context_snapshot (
    context_id     UUID        NOT NULL,
    at_sequence_no BIGINT      NOT NULL,
    fold_version   INT         NOT NULL,
    state          JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (context_id, at_sequence_no, fold_version)
);

-- Loader: newest snapshot for the CURRENT fold version only.
CREATE INDEX idx_snapshot_latest
    ON context_snapshot (context_id, fold_version, at_sequence_no DESC);

CREATE TABLE projection_offset (
    projection       VARCHAR(64) NOT NULL,
    context_id       UUID        NOT NULL,
    last_sequence_no BIGINT      NOT NULL DEFAULT 0,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (projection, context_id)
);
```

For cyclic Contexts with no Terminal State, partition the log by time and archive rather than retain everything hot:

```sql
-- For a vending machine transitioning every few seconds, monthly partitions.
CREATE TABLE transition_log_cyclic (
    LIKE transition_log INCLUDING DEFAULTS INCLUDING CONSTRAINTS
) PARTITION BY RANGE (recorded_at);

CREATE TABLE transition_log_cyclic_2026_08 PARTITION OF transition_log_cyclic
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');
```

Archiving an old partition is only safe if a snapshot exists at or after its final sequence number — otherwise full replay becomes impossible and the "snapshots are a cache" invariant is quietly broken. That check belongs in the archive job:

```sql
-- Refuse to archive a partition with no covering snapshot.
SELECT l.context_id, max(l.sequence_no) AS last_archived_seq,
       (SELECT max(at_sequence_no) FROM context_snapshot s WHERE s.context_id = l.context_id) AS snap_seq
  FROM transition_log_cyclic_2026_02 l
 GROUP BY l.context_id
HAVING coalesce((SELECT max(at_sequence_no) FROM context_snapshot s
                  WHERE s.context_id = l.context_id), -1) < max(l.sequence_no);
-- Any rows returned == do not archive yet.
```

Detecting projection lag, which must be monitored or the model's weakness becomes invisible:

```sql
SELECT p.projection,
       max(l.sequence_no) - max(p.last_sequence_no) AS entries_behind,
       now() - max(l.recorded_at)                   AS oldest_unprojected
  FROM projection_offset p
  JOIN transition_log l ON l.context_id = p.context_id
 GROUP BY p.projection
 ORDER BY entries_behind DESC;
```

## Tradeoffs

| Dimension | Snapshot model | Event-sourced |
|---|---|---|
| Read current State | One indexed row read | Snapshot + tail fold, or projection read |
| Query by Status | Trivial | Needs a projection |
| History exactness | Log kept alongside; can diverge | Structurally exact |
| "State at time T" | Not answerable | One query |
| New read model | Backfill migration, history guessed | Replay, correct by construction |
| Concurrency token | `(status, version)` predicate | `UNIQUE (context_id, sequence_no)` |
| Storage volume | One row per Context | One row per Transition, forever |
| Schema evolution | Migrate rows, forget old shape | Upcast every historical shape, forever |
| GDPR erasure | `DELETE`/anonymize | Crypto-shredding, designed in up front |
| Debuggability | Read the row | Needs a history viewer |
| Team cost | None | Real and ongoing |

| Decision | Position |
|---|---|
| Log contents | Transitions that happened, past tense. Rejected Triggers go to `guard_violations`, never the log |
| Derived values | Recorded in `metadata` at write time. Never recomputed during replay |
| Fold purity | No I/O, no clock, no randomness. Enforce by making the fold a component with no dependencies |
| Ordering key | `sequence_no` only. `occurred_at` is for temporal queries, never for replay order |
| Snapshot role | Cache. Deleting all snapshots must be safe, only slow |
| Snapshot cadence | Every 100–1,000 Transitions, by entry count not elapsed time |
| Snapshot invalidation | `fold_version` column; a changed fold ignores old snapshots |
| Primary `status` projection | Inline, same transaction — the next Guard reads it |
| Other projections | Asynchronous, idempotent by `last_sequence_no`, lag monitored |
| Immutability | `REVOKE UPDATE, DELETE` on the log table |
| When to adopt | Exact history required by regulation or product, or several materially different read models. Otherwise the hybrid |

## Interview Angle

- "Where is the truth?" is the question that reveals whether a candidate understands event sourcing or has only heard of it. If both the `status` column and the log are described as authoritative, they have built a snapshot model with extra steps.
- Ask what happens when the pricing logic changes and an old Trip is replayed. The correct answer — the fare was recorded in the entry's metadata and is never recomputed — is the single sharpest test of whether someone has actually operated an event-sourced system.
- Snapshots invite a good follow-up: "what if the fold logic changes?" Every snapshot is invalid, and without a `fold_version` the system silently deserializes stale shapes.
- The strongest candidates volunteer the hybrid — authoritative log plus inline-projected `status` — and can say why making the Context's own Status eventually consistent is a mistake: the next Transition's Guard reads it.
- Watch for the ordering trap. A candidate who replays by `occurred_at` has a system that reorders itself under clock skew. `sequence_no` is the only ordering authority.
- GDPR is a fair senior-level probe. "How do you delete a rider's data from an append-only log?" Crypto-shredding is the answer; "we would just delete the rows" concedes the log was never immutable.

## Key Takeaways

- Event sourcing makes the ordered Transition Log the only authority; the current State is a fold over it and the `status` column becomes a rebuildable projection.
- The log stores Transitions that happened, not commands that were requested. Rejected Triggers never enter it, which keeps replay a pure, unconditional fold.
- Every value derived from mutable external data must be recorded in the entry's `metadata` at write time. Recomputing it during replay reproduces today's answer, not history's.
- Replay order is `sequence_no`, never `occurred_at`. Wall clocks are not monotonic and will reorder correctly-written entries.
- Snapshots bound replay cost and are strictly a cache: reconstructible from zero, versioned by fold logic, written every N Transitions, safe to delete.
- Project the Context's own `status` inline in the same transaction; project everything else asynchronously with idempotency by `last_sequence_no` and monitored lag.
- The append itself is the optimistic lock via `UNIQUE (context_id, sequence_no)`, replacing the `(status, version)` predicate with a constraint the database always enforces.
- Adopt the full model when exact history is a requirement or several read models must be derived; otherwise the hybrid — authoritative log, inline `status`, no full fold on the read path — delivers most of the value.
- Next: [Saga as a Distributed State Machine](../06-saga-as-a-distributed-state-machine/README.md) applies this log-as-authority idea to a lifecycle that spans several services.

## Further Reading

- Greg Young, "CQRS and Event Sourcing" talks and *Versioning in an Event Sourced System* — the definitive treatment of upcasting and schema evolution over an immutable log.
- Martin Fowler, "Event Sourcing" and "Retroactive Event" (martinfowler.com) — clear on what replay can and cannot fix, including the recompute-versus-record decision.
- Martin Kleppmann, *Designing Data-Intensive Applications*, Chapter 11 — "Databases and Streams," particularly change data capture and the log-as-source-of-truth argument.
- Vaughn Vernon, *Implementing Domain-Driven Design*, Appendix A — practical event-store schema design including snapshotting cadence.
