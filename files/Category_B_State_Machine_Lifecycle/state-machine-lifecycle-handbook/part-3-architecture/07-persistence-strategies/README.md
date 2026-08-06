# Persistence Strategies

> Snapshot, log, or both — what each choice makes cheap, what it makes impossible, and how to keep the two representations from disagreeing.

**Depends on:** [Part II — Context](../../part-2-domain-model/02-context/README.md), [Part II — State](../../part-2-domain-model/03-state/README.md), [Part II — Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Part II — Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Layered Architecture for Stateful Systems](../01-layered-architecture-for-stateful-systems/README.md), [Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md)
**Used by:** [Caching State](../09-caching-state/README.md), [Scaling Stateful Services](../10-scaling-stateful-services/README.md), [Part IV — Event Sourcing for State History](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md), [Part IV — Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

## Core Idea

There are exactly three ways to persist a state machine: store only where it is now (**current snapshot**), store only how it got there (**transition log**), or store both. Snapshot-only makes every read trivial and every "how did this happen" question unanswerable. Log-only makes history perfect and every read a fold. Both — with the snapshot treated as a *derived, verifiable* projection of the log — is the recommendation for essentially every business lifecycle, and the interesting engineering is in keeping the two provably consistent.

## Concept

### Current-snapshot-only

One row per Context, with a `status` column that is overwritten on each Transition.

```mermaid
flowchart LR
    T1["Transition 1"] --> R["trips row<br/>status = IN_PROGRESS<br/>version = 3"]
    T2["Transition 2"] --> R
    T3["Transition 3"] --> R
    R -.->|"previous values"| GONE["destroyed"]
```

What it makes cheap: reads are a primary-key lookup, concurrency control is a single row's `version`, the schema is one table, and storage is O(number of Contexts).

What it makes impossible — and these are not hypothetical inconveniences but the actual questions that arrive in production:

- "This trip shows `CANCELLED`. Who cancelled it, when, and why?" No answer exists.
- "Support says the order was never `PAID`, the customer has a receipt." No answer exists.
- "How long do orders typically sit in `PACKED`?" Requires history the schema discarded.
- "A bug set 12,000 orders to `SHIPPED` incorrectly. Revert them to their prior State." No prior State is recorded, so the fix is manual archaeology through application logs.

Snapshot-only is defensible in exactly two situations. First, ultra-high-frequency machines where the history has no business meaning and the write volume would dwarf everything else — a traffic light transitioning every 30 seconds forever, where what matters is the current phase and a sampled metric, not 3 million log rows per light per year. Second, genuinely disposable Contexts: an in-memory websocket session state machine that dies with the connection.

### Transition-log-only (event-sourced)

Append-only rows; the current State is *computed* by folding the log.

```mermaid
flowchart LR
    L1["seq 1: null -> REQUESTED"] --> L2["seq 2: REQUESTED -> DRIVER_ASSIGNED"]
    L2 --> L3["seq 3: DRIVER_ASSIGNED -> IN_PROGRESS"]
    L3 --> F["fold(log) -> current State"]
    F --> S["IN_PROGRESS"]
```

What it makes cheap: perfect auditability, time-travel (State as of any timestamp), retroactive derivation of new projections from history that was recorded before anyone wanted them, and debugging that needs no log files because the domain history *is* the record.

What it makes expensive, and these costs are structural rather than incidental:

- **Every read is a fold.** Reading one Trip's State means reading all its rows. For a 6-row Trip that is fine; for a vending machine with 400,000 rows it is not, which is what snapshotting inside an event-sourced system exists to fix.
- **Concurrency control moves to the log.** There is no `version` column to compare-and-set, so the mechanism becomes "append at `sequence_no = N+1` and let the unique constraint reject the loser." That works, and it is exactly the constraint from [Chapter 6](../06-concurrency-control-for-transitions/README.md) doing double duty.
- **Queries across Contexts become impractical.** "How many trips are `IN_PROGRESS` right now?" requires folding every Trip's log. This is the decisive practical objection: operational and reporting queries are inherently snapshot-shaped, so a log-only system inevitably grows a projection — at which point it is the "both" model with extra steps.
- **Schema evolution of the log is forever.** A log row written three years ago must still be interpretable by today's fold function.

### Both — snapshot as a verifiable projection of the log

The recommended model: the log is the **authority**, the snapshot is a **derived index** for reads, and both are written in the same transaction ([Chapter 1](../01-layered-architecture-for-stateful-systems/README.md)).

```mermaid
flowchart TD
    TR["Transition committed"] --> TX["One transaction"]
    TX --> A["INSERT transition_log (seq = N+1)"]
    TX --> B["UPDATE trips SET status, version = N+1"]
    A --> INV["Invariant: trips.version = MAX(transition_log.sequence_no)<br/>AND trips.status = log row at that sequence"]
    B --> INV
    INV --> USE1["Reads and operational queries: snapshot"]
    INV --> USE2["Audit, replay, debugging, time travel: log"]
```

The design detail that makes this model *verifiable* rather than merely conventional: **align `version` with `sequence_no`.** If the Context's `version` is defined to equal the sequence number of its newest log row, then a single query detects any divergence across the entire table, and reconciliation becomes a scheduled job rather than an incident response. Without that alignment, `version` and `sequence_no` are two independent counters and divergence is undetectable in aggregate.

This yields a clean division of labor:

| Question | Answered from |
|---|---|
| What State is Trip 42 in? | snapshot (`status`) |
| How many Trips are `IN_PROGRESS`? | snapshot (indexed scan) |
| Which Trips are stuck past SLA? | snapshot (`status`, `status_changed_at`) |
| Who cancelled Trip 42 and when? | log |
| What State was Trip 42 in at 14:03 yesterday? | log |
| Median dwell time in `DRIVER_ASSIGNED` | log |
| Rebuild the snapshot after a bad deploy | log → replay |
| Did a forbidden Transition ever commit? | log (validate the trace against the machine) |

That last row is a capability worth calling out. Because the machine definition is inspectable data ([Chapter 2](../02-state-pattern-vs-transition-table-vs-framework/README.md)), the entire Transition Log can be **validated against it** — every consecutive pair `(from_status, trigger, to_status)` must correspond to a real Transition. Running that check finds the damage of a past concurrency bug that no other artifact records.

### Rebuilding current State by replaying the log

Replay is the recovery mechanism the "both" model buys, and it has three distinct uses: repairing a corrupted snapshot, backfilling a new projection, and answering time-travel queries.

```mermaid
sequenceDiagram
    participant J as Rebuild job
    participant L as transition_log
    participant D as Machine definition
    participant S as Snapshot table

    J->>L: SELECT * WHERE context_id = 42 ORDER BY sequence_no
    L-->>J: rows 1..N
    J->>D: validate each (from, trigger, to) is a defined Transition
    D-->>J: valid (or report the invalid pair and stop)
    Note over J: fold: state = rows[N].to_status, version = N
    J->>S: UPDATE trips SET status, version WHERE id = 42
```

Two disciplines make replay trustworthy. **Replay must validate, not just take the last row.** Blindly setting `status` to the newest `to_status` propagates whatever corruption exists; folding through the machine definition and failing loudly on an impossible pair is what turns replay into a repair. And **replay must be side-effect free.** Actions already fired when the original Transition committed; re-firing them during a rebuild would re-charge cards. Replay reconstructs State only, which is why Actions live in the outbox and not in the replay path.

### Snapshotting for performance

For long-lived or cyclic Contexts, the log grows without bound and the fold becomes the bottleneck. The standard remedy is a periodic **checkpoint**: persist the folded State at `sequence_no = N` so that a later read folds only rows after N.

Note the terminology carefully: this is a *checkpoint inside a log-authoritative design*, distinct from the *current-snapshot row* of the "both" model. In practice the snapshot table already serves as a continuously-maintained checkpoint at every sequence number, which is precisely why the "both" model needs no separate checkpointing machinery for reads. Explicit checkpoints become necessary only for time-travel at scale ("State as of last Tuesday" for a Context with 400,000 rows) and for [Event Sourcing for State History](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md), where the log is the sole authority.

### Retention, partitioning, and Terminal States

Log volume is the operational cost of this model, and it is controlled by two levers.

**Partition by time** for cyclic, high-frequency machines. A traffic light's log is only interesting for recent incident investigation, so monthly partitions with a 90-day drop policy keep the table bounded. Partitioning by `context_id` hash is the wrong choice here: the dominant query is per-Context history, which a `context_id` index already serves, and the dominant maintenance operation is dropping old data, which time partitioning makes free.

**Archive on reaching a Terminal State** for acyclic lifecycles. A Trip that is `COMPLETED` will never transition again ([Terminal State](../../part-2-domain-model/08-terminal-state/README.md)), so its row is dead weight in the hot table that every operational query filters out. Moving Terminal Contexts to an archive table — or a partition — keeps the working set proportional to *active* Contexts rather than total lifetime Contexts, which is what makes a system with 800 million historical orders still answer "which orders are stuck?" in milliseconds. Terminal States are what make this safe: there is no risk of an archived Context needing to transition, by definition.

Regulated domains (payments, ATM withdrawals, medical) invert the retention question: the log must be kept for a legally mandated period and must be tamper-evident. That is where a hash chain over log rows earns its cost — each row stores a digest of its predecessor, so deletion or modification of any historical row is detectable.

## Model / Design

Strategy selection by Context profile:

| Context profile | Example | Log rows per Context | Strategy |
|---|---|---|---|
| Short acyclic lifecycle, business-critical | Trip, Order, Withdrawal | 5–15 | **Both**, log kept indefinitely or archived on Terminal |
| Long-lived, high-frequency, cyclic | Traffic light, vending machine | 10⁴–10⁶ | Both, log time-partitioned with aggressive retention; consider sampling |
| Regulated financial | ATM withdrawal, invoice | 5–20 | Both, log immutable + hash-chained, retention by statute |
| Ephemeral, in-memory | WebSocket session, game character animation | n/a | Snapshot only, in memory; nothing persisted |
| Configurable workflow with audit as a feature | Document approval | 10–100 | Both; the log *is* a product surface shown to users |
| Analytical replay required | Subscription billing | 20–200 | Both + explicit checkpoints for time travel |

### The invariant, stated precisely

For every Context:

```
trips.version = MAX(transition_log.sequence_no WHERE context_id = trips.id)
trips.status  = (transition_log row at that sequence).to_status
```

Anything else is corruption, and it is corruption a scheduled job can find. Three causes produce it in practice: a code path that assigns `status` without appending the log (which is why [Chapter 3](../03-explicit-vs-implicit-modeling/README.md) insists on a single `transitionTo` method), a lost update that let two Transitions commit ([Chapter 6](../06-concurrency-control-for-transitions/README.md)), and a manual `UPDATE` run by an engineer during an incident. The third is the most common, and it is the argument for making the reconciliation job's alert route to a human rather than auto-repairing: an unexplained divergence is information.

### Cyclic machines and the meaning of "history"

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> HasMoney : insertMoney [amount > 0]
    HasMoney --> Dispensing : selectProduct [inStock and balance >= price]
    HasMoney --> Idle : cancel
    Dispensing --> Idle : dispense [dispenserHealthy]
    Dispensing --> OutOfService : dispense [dispenserJammed]
    OutOfService --> Idle : serviceComplete [technicianAuthenticated]
```

This machine never terminates, so "the Transition Log of a vending machine" is an unbounded stream, and the useful unit of history is not the machine's whole life but a **session** — one `Idle → ... → Idle` excursion. Modelling that session as its own Context with its own Terminal State converts an unbounded log into many short, archivable ones, and makes the business question ("did this purchase succeed?") answerable by primary key. That is the same insight as the ATM's session-versus-withdrawal split from [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), applied to persistence: **if the log is unbounded, look for a missing Context.**

## Code

The fold — the whole of replay, in the form the rebuild job and the time-travel query share.

```java
package com.handbook.statemachine.persistence;

@Component
class TransitionLogReplayer {

    private final StateMachineDefinition<TripStatus, TripTrigger> definition;

    /** Folds a Context's log, validating every step against the machine definition. */
    ReplayResult replay(List<TransitionLogEntry> log) {
        TripStatus current = null;                       // before the first Transition
        long expectedSeq = 1;

        for (TransitionLogEntry e : log) {
            if (e.sequenceNo() != expectedSeq++)
                return ReplayResult.gap(e.contextId(), e.sequenceNo());
            if (!Objects.equals(e.fromStatus(), current))
                return ReplayResult.brokenChain(e, current);
            if (current != null && definition.find(current, e.trigger()).isEmpty())
                return ReplayResult.undefinedTransition(e, current);
            current = e.toStatus();
        }
        return ReplayResult.ok(current, log.size());      // status and version
    }

    /** Time travel: State as of an instant. Same fold, truncated input. */
    Optional<TripStatus> statusAsOf(UUID contextId, Instant at) {
        return log.findByContextUpTo(contextId, at).stream()
                  .reduce((a, b) -> b)                    // last entry at or before `at`
                  .map(TransitionLogEntry::toStatus);
    }
}
```

The three failure modes returned by `replay` are the diagnostic vocabulary: a **gap** means log rows were deleted or an append failed silently; a **broken chain** means a Transition was written without reading the true current State; an **undefined Transition** means a forbidden move committed, almost always a concurrency bug or a manual `UPDATE`.

The reconciliation job — the reason the invariant is worth aligning:

```java
@Component
class SnapshotReconciler {

    /** Runs nightly. Reports, does not silently repair — divergence is information. */
    @Scheduled(cron = "0 30 2 * * *")
    void reconcile() {
        List<Divergence> found = repository.findSnapshotLogDivergences(1000);
        for (Divergence d : found) {
            var result = replayer.replay(logRepository.findByContext(d.contextId()));
            meters.counter("statemachine.divergence", "kind", result.kind().name()).increment();
            log.error("Context {} diverged: snapshot status={} version={}, log implies {}",
                      d.contextId(), d.snapshotStatus(), d.snapshotVersion(), result);
        }
    }

    /** Explicit, audited repair — invoked by an operator after triage, never automatically. */
    @Transactional
    void repairFromLog(UUID contextId, String ticketRef) {
        var result = replayer.replay(logRepository.findByContext(contextId));
        if (!result.isOk()) throw new UnrepairableContextException(contextId, result);
        repository.forceSnapshot(contextId, result.status(), result.version());
        auditRepository.record(contextId, "SNAPSHOT_REPAIRED_FROM_LOG", ticketRef);
        // No Actions are re-fired: replay reconstructs State only.
    }
}
```

## Database

The two-table core, with the alignment invariant made explicit and enforceable.

```sql
CREATE TABLE trips (
    id                UUID PRIMARY KEY,
    status            VARCHAR(32) NOT NULL,
    version           BIGINT      NOT NULL DEFAULT 0,   -- == newest sequence_no
    status_changed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT trips_status_valid CHECK (status IN
        ('REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS','COMPLETED','CANCELLED','EXPIRED'))
);

CREATE TABLE transition_log (
    id           UUID PRIMARY KEY,
    context_id   UUID        NOT NULL REFERENCES trips(id),
    sequence_no  BIGINT      NOT NULL,
    from_status  VARCHAR(32),                            -- NULL only for sequence_no = 1
    to_status    VARCHAR(32) NOT NULL,
    trigger      VARCHAR(64) NOT NULL,
    trigger_id   VARCHAR(128),
    actor        VARCHAR(128),
    metadata     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    prev_hash    CHAR(64),                               -- tamper-evidence, regulated domains
    CONSTRAINT transition_log_seq_unique UNIQUE (context_id, sequence_no),
    CONSTRAINT transition_log_initial_from CHECK
        ((sequence_no = 1 AND from_status IS NULL) OR (sequence_no > 1 AND from_status IS NOT NULL))
);

CREATE INDEX idx_transition_log_context ON transition_log (context_id, sequence_no DESC);
CREATE INDEX idx_transition_log_time ON transition_log (occurred_at);
```

The log is append-only, and that should be enforced rather than assumed:

```sql
CREATE RULE transition_log_no_update AS ON UPDATE TO transition_log DO INSTEAD NOTHING;
CREATE RULE transition_log_no_delete AS ON DELETE TO transition_log DO INSTEAD NOTHING;
-- Retention is then performed by dropping partitions, never by DELETE.
```

Divergence detection, the query the reconciler runs:

```sql
SELECT t.id, t.status AS snapshot_status, t.version AS snapshot_version,
       l.to_status AS log_status, l.sequence_no AS log_sequence
  FROM trips t
  LEFT JOIN LATERAL (
      SELECT to_status, sequence_no
        FROM transition_log
       WHERE context_id = t.id
       ORDER BY sequence_no DESC
       LIMIT 1
  ) l ON true
 WHERE l.sequence_no IS DISTINCT FROM t.version
    OR l.to_status  IS DISTINCT FROM t.status
 LIMIT 1000;
```

Time partitioning for a cyclic machine's log:

```sql
CREATE TABLE traffic_light_transition_log (
    id          UUID        NOT NULL,
    context_id  UUID        NOT NULL,
    sequence_no BIGINT      NOT NULL,
    from_status VARCHAR(16),
    to_status   VARCHAR(16) NOT NULL,
    trigger     VARCHAR(32) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL
) PARTITION BY RANGE (occurred_at);

CREATE TABLE traffic_light_transition_log_2026_08
    PARTITION OF traffic_light_transition_log
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

-- Retention: instant, no vacuum pressure, no DELETE.
DROP TABLE traffic_light_transition_log_2026_05;
```

Archiving Terminal Contexts to keep the working set small:

```sql
-- Move Contexts that can never transition again out of the hot table.
WITH moved AS (
    DELETE FROM trips
     WHERE status IN ('COMPLETED','CANCELLED','EXPIRED')
       AND status_changed_at < now() - INTERVAL '90 days'
    RETURNING *
)
INSERT INTO trips_archive SELECT * FROM moved;
```

The archive move is safe precisely because Terminal States have no outgoing Transitions; the 90-day delay exists so that support workflows and late-arriving events still find the row in the hot table.

## Tradeoffs

| Dimension | Snapshot only | Log only | Both (recommended) |
|---|---|---|---|
| Read current State | O(1) | O(rows) or O(rows since checkpoint) | O(1) |
| Cross-Context queries ("how many are stuck") | trivial | impractical | trivial |
| Audit: who/when/why | impossible | perfect | perfect |
| Time travel | impossible | native | via log |
| Storage | O(Contexts) | O(Transitions) | O(Contexts + Transitions) |
| Writes per Transition | 1 | 1 | 2 (+1 outbox) in one transaction |
| Concurrency control target | `version` on the row | unique `sequence_no` | both, aligned |
| Recovery from corrupted current State | impossible | native | replay from log |
| New projection from old history | impossible | native | native |
| Schema evolution burden | low | high — old rows must stay interpretable | moderate |
| Detects a past forbidden Transition | no | yes | yes |

Positions, stated without hedging. Use **both** for every business lifecycle; the second write is cheap and the questions it answers are guaranteed to be asked. Use **snapshot-only** only for ephemeral in-memory Contexts or when write volume genuinely dominates and history has no business meaning — and in the latter case, sample the log rather than discarding it entirely. Reject **log-only** for operational systems: the first "how many are in State X" requirement forces a projection, and a projection plus a log is the "both" model. Align `version` with `sequence_no` so divergence is detectable by one query. Enforce append-only with rules and perform retention by dropping partitions. And never let a reconciler auto-repair silently — divergence means a bug or a manual `UPDATE`, and both deserve a human.

## Interview Angle

- "How do you store the state?" invites the shallow answer "a status column." The follow-up that separates candidates is "support says this order was refunded twice — prove what happened." Without a Transition Log there is no answer, and strong candidates volunteer the log before being asked.
- Ask whether the snapshot and the log can disagree. The expected answer names the single transaction, and the excellent answer adds a reconciliation job and the `version = sequence_no` alignment that makes detection a single query.
- Ask what replay does about Actions. Re-firing them is the trap; replay reconstructs State only, which is why Actions live in an outbox.
- Ask about a vending machine or traffic light with millions of Transitions. The expected escalation is partitioning and retention; the senior answer notices that an unbounded log usually signals a missing Context (the *session*) and reframes the problem.
- Full event sourcing is a common over-answer. Probe with "how do you find all trips currently in progress?" — if the answer is "fold every trip's log," the candidate has not costed the operational queries.
- Terminal States as an archiving trigger is a strong, concrete signal that the candidate has operated a large lifecycle table.

## Key Takeaways

- Three strategies exist; the log is authoritative and the snapshot is a derived read index, written in the same transaction.
- Snapshot-only discards the answers to every audit, dwell-time, and "who did this" question — questions that will be asked.
- Log-only makes cross-Context operational queries impractical, so it inevitably grows a projection and becomes the "both" model.
- Define `version` to equal the newest `sequence_no`; that alignment turns divergence detection into one query and reconciliation into a scheduled job.
- Replay validates each `(from, trigger, to)` triple against the machine definition rather than trusting the last row, and it never re-fires Actions.
- Control log growth by time-partitioning cyclic machines and archiving Contexts once they reach a Terminal State — safe precisely because Terminal States have no outgoing Transitions.
- An unbounded Transition Log is usually a symptom of a missing Context: the session, not the device, is the thing with a lifecycle worth recording.
