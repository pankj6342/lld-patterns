# Transition Log and History

> The append-only record of every Transition a Context has taken — why it is the authority on *how* a Context got here, even though the `status` column is the authority on *where* it is.

**Depends on:** [Transition](../04-transition/README.md), [Context](../02-context/README.md), [Trigger and Event](../06-trigger-and-event/README.md), [Terminal State](../08-terminal-state/README.md)
**Used by:** [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md), [Part IV — Event Sourcing for State History](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md), [Part IV — Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

## Core Idea

The `status` column answers "where is this Context now" in one indexed read. The Transition Log answers "how did it get here, when, triggered by whom, and what was rejected along the way" — questions the `status` column structurally cannot answer, because it holds one value and overwrites it. Both are needed, they are written in the same transaction, and each is the authority on a different question. Treating the log as optional audit decoration is the mistake; it is the only durable evidence that the machine behaved correctly.

## Concept

### Two sources of truth, for two different questions

This looks like a violation of single-source-of-truth, and it is worth being precise about why it is not.

The Transition Log is the *primary* record: it is append-only, immutable, and complete. The `status` column is a **derived summary** — mathematically, the `to_status` of the highest-sequence log row. It exists because deriving the current State by scanning history costs O(history) per read, and lifecycle systems read current Status constantly (every API response, every list view, every dispatch decision) while reading history rarely.

So the relationship is: log is truth, `status` is a materialised cache of one projection of that truth, and the two are kept consistent by being written in the same transaction. Framed that way, the redundancy is a deliberate denormalisation with a clear invariant:

```text
context.status == (SELECT to_status FROM transition_log
                    WHERE context_id = context.id
                    ORDER BY sequence_no DESC LIMIT 1)
```

That invariant is checkable, and checking it periodically across the whole table is a genuinely useful integrity job — a mismatch means some code path updated `status` without appending, which is the highest-severity bug class in a lifecycle system.

```mermaid
flowchart LR
    L["transition_log<br/>(append-only, complete)"] -->|"fold: last row's to_status"| S["context.status<br/>(materialised, one row)"]
    L -->|"O(n) scan"| Q1["How did we get here?<br/>Who triggered it? When?"]
    S -->|"O(1) index read"| Q2["Where is it now?<br/>What is stuck?"]
```

The Part IV chapter on [event sourcing](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md) takes this to its logical conclusion by *removing* the `status` column and folding on every read, with a snapshot optimisation. Part II's position is the pragmatic default: keep both, write both atomically.

### What only the log can answer

Five questions that arrive in production and are unanswerable from a `status` column:

*"The customer says they were charged a cancellation fee unfairly."* Requires knowing whether the Trip was in `REQUESTED` or `DRIVER_ASSIGNED` when `cancel` arrived — a State it is no longer in.

*"How long do Orders sit in `AWAITING_PAYMENT`?"* Requires the timestamp of entry into that State and of exit from it. `status_changed_at` gives only the most recent Transition.

*"Did this Transition happen twice?"* Requires the `trigger_id` of every applied Transition.

*"Who cancelled this?"* Requires the actor recorded at the moment of the Transition, not the row's current `updated_by`.

*"What did the machine do between 14:02 and 14:04 when the incident happened?"* Requires an ordered history.

Each of these is a support ticket, a compliance request, or an incident. Building the log after the first one arrives is possible; the history before that point is gone forever.

### Append-only means append-only

The log's value depends entirely on being trustworthy, and trustworthiness comes from immutability. No `UPDATE`, no `DELETE`, no correction in place. A wrongly recorded Transition is corrected by appending a compensating Transition — the same discipline a financial ledger uses, for the same reason.

This is worth enforcing at the database level rather than by convention, because the convention will be violated during an incident by someone trying to help. Postgres rules or a trigger that raises on `UPDATE`/`DELETE` cost nothing and remove the possibility.

The one legitimate mutation is *purging by retention*, which should be done by dropping a whole partition rather than deleting rows — both because it is instant and because it leaves no ambiguity about whether a gap is a purge or a bug.

### Sequence numbers, not timestamps, define order

Timestamps are insufficient for ordering. Two Transitions in the same millisecond are common, clocks move backward during NTP corrections, and a Transition's `occurred_at` (domain time) can legitimately precede an earlier Transition's. A per-Context monotonic `sequence_no` with a unique constraint solves all three, and it does one more thing: it makes concurrent double-appends *fail*.

If two threads both read a Trip at version 5 and both try to append `sequence_no = 6`, one gets a unique-constraint violation. That is a second, independent line of defence alongside the `version` column's optimistic lock — and belt-and-braces is appropriate here, because the failure mode without it is a Context with two conflicting histories.

`sequence_no` should be assigned as `version + 1` (or from the count of existing rows) inside the transaction, never from a global sequence — a global sequence would be a contention point and would leak information about other Contexts' activity.

### What belongs in the log, and what does not

**In:** every applied Transition, with from-Status, to-Status, Trigger type, `trigger_id`, actor, timestamps (both domain and record time), and a small metadata blob for the facts that explain the Transition.

**Out:** rejected Transitions. A Guard denial did not happen to the Context; recording it in the log breaks the property that folding the log reproduces the Context's path, and it inflates the table with the most frequent event in the system. Denials belong in `guard_violations` ([Chapter 5](../05-guard/README.md)).

**Out:** Action outcomes. Whether `capturePayment` succeeded is tracked in `action_outbox` ([Chapter 7](../07-action/README.md)). The log records that the Transition into `COMPLETED` happened; the effect's fate is a separate concern with its own retry lifecycle.

**Out:** large payloads. The metadata blob should hold the handful of fields needed to explain the decision (the reported location, the amount, the denial-free Guard inputs), not the whole Trigger. A log row is read during incidents and archived forever; keeping it small is what keeps it usable.

The boundary is best stated as: *the log records State changes, not attempts and not effects.*

### Full payloads versus deltas

A tempting extension is to record the Context's entire state in each log row, making the log a complete point-in-time history. This is a real design (it is close to event sourcing with fat events) and it buys the ability to answer "what did this Order look like on 3 March?"

The cost is size — a Trip with 20 fields logged 6 times is 120 field-values, most unchanged — and drift, because the snapshot's shape must be versioned as the Context evolves. The middle position, and the recommended default, is to record the *changed* fields relevant to the Transition in `metadata`, and accept that full point-in-time reconstruction requires the event-sourced model from Part IV.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    DriverAssigned --> Requested : driverCancels [reassignmentAllowed]
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    DriverAssigned --> InProgress : startTrip [driverAtPickup]
    InProgress --> Completed : completeTrip [atDropoff]
    Completed --> [*]
```

The reassignment loop is exactly why the log matters. A Trip that ends `COMPLETED` may have visited `DRIVER_ASSIGNED` three times with three different drivers. The `status` column shows `COMPLETED`; the `driver_id` column shows the last driver. Only the log shows that two drivers were assigned and cancelled first — which is the entire content of a driver-reliability metric and of any dispute about why the ride took 25 minutes to start.

## Model / Design

### Fields

| Field | Type | Required | Notes |
|---|---|---|---|
| `id` | UUID | Yes | Row identity; useful for referencing a specific log entry externally |
| `contextId` | UUID | Yes | The owning Context; the log is a child collection |
| `contextType` | String | Yes | Present when one log table serves several machine types |
| `sequenceNo` | long | Yes | Per-Context monotonic; unique with `contextId`; equals the resulting `version` |
| `fromStatus` | Status | No | Null only for the initial Transition into the first State |
| `toStatus` | Status | Yes | The State after this Transition |
| `trigger` | TriggerType | Yes | Which Trigger caused it |
| `triggerId` | String | No | Idempotency key; unique with `contextId` when present |
| `triggerMode` | COMMAND / EVENT / TIMER | Yes | Distinguishes user action from system action in every report |
| `actor` | String | No | User id, service name, or `system:timer` |
| `guardName` | String | No | Which Guard permitted it — valuable when several rows share `(from, trigger)` |
| `metadata` | JSONB | No | The small set of facts explaining the decision |
| `occurredAt` | Instant | Yes | Domain time, from the Trigger |
| `recordedAt` | Instant | Yes | Commit time, from the database |
| `correlationId` | String | No | Ties this Transition to a wider business flow |

`occurredAt` and `recordedAt` are both required for the reason established in [Trigger and Event](../06-trigger-and-event/README.md): a queue backlog makes them diverge, business duration calculations need the first, and operational forensics need the second. Systems with one field discover they needed the other while reconstructing an incident timeline.

`sequenceNo` equalling the resulting `version` is a small, high-value convention: it makes the optimistic-lock counter and the log position the same number, so "Trip at version 7" and "log entry 7" describe the same moment, and a client holding a version can fetch exactly the history it has not seen.

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [Context](../02-context/README.md) | 1 Context → 0..* entries | Owned child; written in the same transaction |
| [Transition](../04-transition/README.md) | 1 definition → 0..* entries | Each entry records one taken Transition |
| [Trigger](../06-trigger-and-event/README.md) | 1 → 0..1 entry | `trigger_id` recorded for deduplication |
| `guard_violations` | disjoint | Rejections live there, never here |
| `action_outbox` | 1 entry → 0..* rows | Actions reference the `sequence_no` that caused them |
| [Terminal State](../08-terminal-state/README.md) | last entry | After a terminal entry, no further appends |

### Common mistakes

**Writing the log asynchronously.** A queue publish after the commit. Under crash or backpressure the log diverges from `status`, and there is no way to repair it because the missing information is exactly what was lost.

**Mutable log rows.** A "correction" `UPDATE` during an incident destroys the log's evidentiary value permanently, and nobody remembers doing it six months later.

**Ordering by timestamp.** Fails on same-millisecond Transitions and on NTP corrections. `sequence_no` exists for this.

**Recording rejections in the log.** Breaks the fold-to-current-Status property and floods the table.

**No `trigger_id`.** Makes duplicate detection impossible after the deduplication window in `trigger_inbox` has been purged, and the log is the only permanent record.

**Unbounded growth with no partitioning.** Especially fatal for cyclic machines. A traffic light logging every phase change produces hundreds of thousands of rows per year per light.

**Storing whole Trigger payloads.** Turns a forensic tool into a data-warehouse problem and occasionally leaks PII into a table with a long retention.

**One global sequence.** Contention plus cross-Context information leakage. Sequence per Context.

## Code

```java
package com.handbook.statemachine.domain;

public record TransitionLogEntry(
        UUID id,
        UUID contextId,
        String contextType,
        long sequenceNo,
        String fromStatus,       // null for the initial Transition
        String toStatus,
        String trigger,
        String triggerId,
        TriggerMode triggerMode,
        String actor,
        String guardName,
        Map<String, Object> metadata,
        Instant occurredAt,
        Instant recordedAt,
        String correlationId
) {
    public TransitionLogEntry {
        if (toStatus == null) throw new IllegalArgumentException("toStatus is required");
        if (sequenceNo < 1) throw new IllegalArgumentException("sequenceNo starts at 1");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
```

A record with a defensive copy and no `with*` methods: there is no API by which an entry can be modified after construction, which is the code-level half of the immutability discipline.

Appending inside the Transition's transaction, with `sequence_no` derived from the Context's new version:

```java
@Repository
public class TransitionLogRepository {

    private final JdbcClient jdbc;

    /**
     * Called from inside the Transition's @Transactional method. The unique index on
     * (context_id, sequence_no) makes a concurrent double-append fail rather than
     * produce two conflicting histories.
     */
    public long append(Trip trip, TransitionDefinition<TripStatus, TripTrigger> def,
                       TripTrigger trigger, String guardName) {
        long seq = trip.version();     // already incremented by applyTransition
        jdbc.sql("""
            INSERT INTO transition_log
                (id, context_id, context_type, sequence_no, from_status, to_status,
                 trigger, trigger_id, trigger_mode, actor, guard_name, metadata,
                 occurred_at, recorded_at, correlation_id)
            VALUES (:id, :ctx, 'TRIP', :seq, :from, :to, :trig, :trigId, :mode,
                    :actor, :guard, :meta::jsonb, :occurred, now(), :corr)
            """)
            .param("id", UUID.randomUUID())
            .param("ctx", trip.id())
            .param("seq", seq)
            .param("from", def.from().name())
            .param("to", def.to().name())
            .param("trig", trigger.type().name())
            .param("trigId", trigger.triggerId())
            .param("mode", trigger.mode().name())
            .param("actor", trigger.actor())
            .param("guard", guardName)
            .param("meta", json.write(explanatoryFacts(trigger)))
            .param("occurred", trigger.occurredAt())
            .param("corr", trigger.correlationId())
            .update();
        return seq;
    }
}
```

Reading the history, and reconstructing a past State — the capability that justifies the table:

```java
public interface TransitionHistory {

    List<TransitionLogEntry> forContext(UUID contextId);

    /** Fold the log up to a point in time. The "what was it on 3 March" query. */
    default Optional<String> statusAt(UUID contextId, Instant at) {
        return forContext(contextId).stream()
                .filter(e -> !e.occurredAt().isAfter(at))
                .max(comparingLong(TransitionLogEntry::sequenceNo))
                .map(TransitionLogEntry::toStatus);
    }

    /** How long the Context spent in each State — impossible without the log. */
    default Map<String, Duration> timeInEachStatus(UUID contextId, Instant now) {
        List<TransitionLogEntry> log = forContext(contextId);
        Map<String, Duration> totals = new LinkedHashMap<>();
        for (int i = 0; i < log.size(); i++) {
            Instant from = log.get(i).occurredAt();
            Instant to = (i + 1 < log.size()) ? log.get(i + 1).occurredAt() : now;
            totals.merge(log.get(i).toStatus(), Duration.between(from, to), Duration::plus);
        }
        return totals;
    }
}
```

The integrity check that should run as a scheduled job — it is the only way to detect a code path that updated `status` without appending:

```java
@Scheduled(cron = "0 15 * * * *")
public void verifyStatusMatchesLog() {
    List<UUID> divergent = jdbc.sql("""
        SELECT t.id
          FROM trips t
          LEFT JOIN LATERAL (
              SELECT to_status, sequence_no FROM transition_log l
               WHERE l.context_id = t.id
               ORDER BY sequence_no DESC LIMIT 1
          ) last ON true
         WHERE last.to_status IS DISTINCT FROM t.status
            OR last.sequence_no IS DISTINCT FROM t.version
        """).query(UUID.class).list();

    if (!divergent.isEmpty()) {
        alerts.critical("Status/log divergence on {} trips: {}", divergent.size(), divergent);
    }
}
```

## Database

```sql
CREATE TABLE transition_log (
    id             UUID         NOT NULL,
    context_id     UUID         NOT NULL,
    context_type   VARCHAR(48)  NOT NULL,
    sequence_no    BIGINT       NOT NULL,
    from_status    VARCHAR(32),                    -- null only for the initial Transition
    to_status      VARCHAR(32)  NOT NULL,
    trigger        VARCHAR(48)  NOT NULL,
    trigger_id     VARCHAR(128),
    trigger_mode   VARCHAR(8)   NOT NULL,
    actor          VARCHAR(128),
    guard_name     VARCHAR(64),
    metadata       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    occurred_at    TIMESTAMPTZ  NOT NULL,
    recorded_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    correlation_id VARCHAR(128),

    PRIMARY KEY (id, recorded_at),                 -- partition key must be in the PK
    CONSTRAINT tl_mode_valid CHECK (trigger_mode IN ('COMMAND','EVENT','TIMER')),
    CONSTRAINT tl_seq_positive CHECK (sequence_no >= 1)
) PARTITION BY RANGE (recorded_at);

CREATE TABLE transition_log_2026_08 PARTITION OF transition_log
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');
CREATE TABLE transition_log_2026_09 PARTITION OF transition_log
    FOR VALUES FROM ('2026-09-01') TO ('2026-10-01');

-- Ordering is a database guarantee, and a concurrent double-append fails here.
CREATE UNIQUE INDEX idx_tl_seq ON transition_log (context_id, sequence_no, recorded_at);

-- Permanent deduplication, outliving the trigger_inbox window.
CREATE UNIQUE INDEX idx_tl_trigger_id ON transition_log (context_id, trigger_id, recorded_at)
    WHERE trigger_id IS NOT NULL;

-- The hot read: one Context's history, newest first.
CREATE INDEX idx_tl_context ON transition_log (context_id, sequence_no DESC);

-- Analytics: transition volume by type over time.
CREATE INDEX idx_tl_analytics ON transition_log (context_type, to_status, recorded_at DESC);

-- Immutability as a database guarantee, not a code review comment.
CREATE RULE tl_no_update AS ON UPDATE TO transition_log DO INSTEAD NOTHING;
CREATE RULE tl_no_delete AS ON DELETE TO transition_log DO INSTEAD NOTHING;
```

Partitioning is on `recorded_at`, not `occurred_at`, for the same reason the Event handbook gives: a Trigger with a two-day-old `occurred_at` processed today must land in today's partition, or it lands in one that may already have been dropped. Retention purges by `DROP TABLE` on the partition, which bypasses the delete rule cleanly.

Note the deliberate absence of a foreign key to `trips(id)`. With one log table serving several `context_type` values, a single FK is impossible, and even for one type an FK would block archiving the Context row while its history is retained. The referential integrity is maintained by the application; the tradeoff is accepted knowingly.

The queries the log exists for:

```sql
-- Full history of one Context.
SELECT sequence_no, from_status, to_status, trigger, trigger_mode, actor, occurred_at
  FROM transition_log
 WHERE context_id = $1
 ORDER BY sequence_no;

-- Time spent in each State, per Context — the SLA and funnel query.
SELECT to_status,
       lead(occurred_at) OVER (ORDER BY sequence_no) - occurred_at AS dwell
  FROM transition_log
 WHERE context_id = $1
 ORDER BY sequence_no;

-- Median dwell time per State across all Trips this week: where the funnel leaks.
SELECT to_status,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY dwell) AS median_dwell
  FROM (
      SELECT context_id, to_status,
             lead(occurred_at) OVER (PARTITION BY context_id ORDER BY sequence_no)
               - occurred_at AS dwell
        FROM transition_log
       WHERE context_type = 'TRIP'
         AND recorded_at >= now() - INTERVAL '7 days'
  ) d
 WHERE dwell IS NOT NULL
 GROUP BY to_status
 ORDER BY median_dwell DESC;

-- Which Trips were reassigned more than once? Invisible in the trips table.
SELECT context_id, count(*) AS assignments
  FROM transition_log
 WHERE context_type = 'TRIP' AND to_status = 'DRIVER_ASSIGNED'
 GROUP BY context_id
HAVING count(*) > 1;
```

That last query is the concrete payoff of the reassignment-loop diagram above: the `trips` table cannot answer it at any price.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Keep a `status` column | Derive from the log every read | Both, written atomically | Both; deriving costs O(history) on the hottest read in the system |
| Log write timing | Same transaction | Async publish | Same transaction; async logs diverge and cannot be repaired |
| Ordering | `occurred_at` | `sequence_no` | `sequence_no`; timestamps collide and move backward |
| Sequence scope | Global | Per Context | Per Context; global is a contention point and leaks activity |
| Log content | Full Context snapshot per row | Changed fields in `metadata` | Metadata; full snapshots belong to the event-sourced model |
| Rejections | In the log | In `guard_violations` | Separate; the log must fold to the actual path |
| Mutability | Convention | DB rules forbidding UPDATE/DELETE | DB rules; the convention breaks during incidents |
| FK to the Context table | Yes | No, app-enforced | No; blocks archival and cannot serve multiple `context_type`s |
| Retention | Keep forever | Partition and drop | Partition always; keep forever only for regulated Contexts |
| Partition key | `occurred_at` | `recorded_at` | `recorded_at`; late arrivals must land in a live partition |

## Interview Angle

- "How do you know how a Context reached its current State?" A candidate whose answer is `updated_at` and `status` has not modelled history at all, and every dispute, SLA, and funnel question will be unanswerable.
- The two-sources-of-truth objection is worth provoking. The correct framing — log is truth, `status` is a materialised projection kept consistent by a shared transaction — is a strong signal of clear thinking.
- Ask whether rejected Transitions go in the log. The right answer separates them and can explain why: the log must fold to the actual path, and denials outnumber Transitions.
- Ordering by timestamp is a common answer worth pushing on: "two Transitions in the same millisecond, and an NTP correction — what now?"
- A candidate who volunteers the periodic `status`-versus-log integrity check has operated a system where the two diverged, which is the most valuable experience in this chapter.
- For high-volume machines, ask about growth. Partitioning on `recorded_at` and dropping partitions, plus the observation that cyclic machines may need sampled logging, is the mature answer.

## Key Takeaways

- The Transition Log is the primary record; `status` is a materialised summary of its last row. Both are written in one transaction.
- The log answers questions the `status` column structurally cannot: dwell time per State, who triggered what, whether a Trigger was duplicated, and what the State was at a past instant.
- Order by a per-Context `sequence_no`, aligned with the Context's `version`. Timestamps are not an ordering.
- Append-only, enforced by database rules. Corrections are compensating appends, never `UPDATE`.
- Rejections go to `guard_violations`; Action outcomes go to `action_outbox`. The log records State changes only.
- Partition by `recorded_at` and purge by dropping partitions; late-arriving Triggers must land in a live partition.
- Run a scheduled check that `status` and `version` match the log's last row — divergence is the highest-severity bug class here.
- Next: [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md) covers the Trigger that is a clock.
