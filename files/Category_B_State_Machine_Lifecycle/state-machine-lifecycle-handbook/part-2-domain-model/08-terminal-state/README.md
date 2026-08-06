# Terminal State

> What "the lifecycle ends here" actually guarantees, why there is almost always more than one Terminal State, and what changes about a Context once it stops moving.

**Depends on:** [State](../03-state/README.md), [Transition](../04-transition/README.md), [Action](../07-action/README.md)
**Used by:** [Transition Log and History](../09-transition-log-and-history/README.md), [Part III — Caching State](../../part-3-architecture/09-caching-state/README.md), [Part IV — Event Sourcing for State History](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)

## Core Idea

A Terminal State has no outgoing Transitions. That single structural property produces a set of guarantees no other State offers: the Status will never change again, so it is safe to cache indefinitely, safe to report on, safe to archive, and safe to treat as an immutable historical fact. Terminality is therefore not a label — it is a promise, and a machine that later adds an outgoing Transition from a "terminal" State has broken every downstream system that trusted the promise.

## Concept

### What terminality guarantees, precisely

Four guarantees, each with a concrete consumer.

**No further Status change.** Any read of this Context's `status` at any future time returns the same value. This is what makes a Terminal Context cacheable with no invalidation strategy — a strong claim, since cache invalidation is otherwise the hardest part of [caching State](../../part-3-architecture/09-caching-state/README.md).

**No further Transition Log entries.** The history is complete. A reporting pipeline can compute final durations, a compliance export can be produced once, and an analytics job need never re-read the row.

**No pending timers.** Every timer must have been cancelled by the exit Action of the State that scheduled it. A Terminal State with an outstanding timer is a latent defect: the timer will fire, find the Context terminal, and either be silently discarded (acceptable) or attempt a Transition (a bug that will eventually be exercised).

**Entry Actions have run, or are in the outbox.** Completion Actions — capturing final payment, releasing held resources, emitting a lifecycle-finished event — were enqueued atomically with the Transition into the Terminal State ([Chapter 7](../07-action/README.md)). Terminality does not guarantee they have *succeeded*, only that they will be retried; a Context can be terminal while its outbox rows are still pending, and conflating the two produces the false conclusion that a `COMPLETED` Order has definitely been paid.

### Multiple Terminal States are the norm

A lifecycle with a single Terminal State is usually under-modelled. Most real machines terminate in at least two ways, and often four:

| Terminality class | Meaning | Examples |
|---|---|---|
| Success | The lifecycle achieved its purpose | `COMPLETED`, `DELIVERED`, `APPROVED`, `SETTLED` |
| Voluntary termination | A party chose to stop it | `CANCELLED`, `WITHDRAWN`, `REJECTED` |
| Failure | The system could not proceed | `FAILED`, `EXPIRED`, `PAYMENT_FAILED` |
| Abandonment | Nobody acted; a timer ended it | `TIMED_OUT`, `ABANDONED`, `LAPSED` |

Collapsing these into one `CLOSED` State destroys the information every downstream consumer needs. Revenue reporting needs success separated from cancellation. Support needs to know whether the customer cancelled or the system failed. Product needs abandonment rates. Recovering the distinction later from a `closure_reason` column is possible but strictly worse, because the Status — the field every query filters on — no longer discriminates.

The counter-pressure is real: each Terminal State adds rows to the Transition matrix and branches to every exhaustive `switch`. The rule that resolves it is the same one from [State](../03-state/README.md): if two candidate Terminal States are treated differently by any consumer — a report, a payout, an SLA, a UI — they are different States.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip [riderInGoodStanding]
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> NoDriversFound : searchTimeout [noDriverAfter5Min]
    Requested --> Cancelled : cancel [byRider]
    DriverAssigned --> InProgress : startTrip [driverAtPickup]
    DriverAssigned --> Cancelled : cancel
    DriverAssigned --> RiderNoShow : noShowTimeout [waited5MinAtPickup]
    InProgress --> Completed : completeTrip [atDropoff]
    InProgress --> Aborted : abortTrip [safetyIncident]

    Completed --> [*]
    Cancelled --> [*]
    NoDriversFound --> [*]
    RiderNoShow --> [*]
    Aborted --> [*]
```

Five Terminal States, and each one is a different business fact with a different financial consequence: `Completed` charges full fare, `RiderNoShow` charges a no-show fee, `Cancelled` may charge a cancellation fee depending on timing, `NoDriversFound` charges nothing and is a supply metric, `Aborted` triggers a safety review. One `CLOSED` State would have made all five indistinguishable in the field every dashboard groups by.

### Terminal is not the same as inactive, archived, or soft-deleted

Three adjacent concepts that get conflated with terminality.

**Inactive** is a State a Context can leave. A suspended subscription can be reactivated; a deactivated user can be re-enabled. These are non-terminal by definition, however dormant they look. The test is whether *any* Trigger is accepted, including an administrative one.

**Archived** is a storage location, not a State. Moving a terminal row to cold storage does not change its Status, and `ARCHIVED` should not appear in the enum. If it does, "archived" becomes a State that erases the distinction between a completed Trip and a cancelled one — exactly the collapse the previous section warns against.

**Soft-deleted** is orthogonal to the lifecycle. A `deleted_at` timestamp can apply to a Context in any State, terminal or not, and represents a records-management decision rather than a lifecycle event. Encoding it as a State means a deleted in-progress Trip loses the information that it was in progress.

### The "reopening" problem

The most common pressure on terminality: the business asks to reopen a `COMPLETED` Order for a return, or to un-cancel a Trip cancelled by mistake. There are three responses, and only two are acceptable.

**Wrong:** add a Transition out of the Terminal State. This retroactively invalidates every cache, report, and archive that trusted terminality, and the breakage is silent — a cached Status served for a Context that has since moved.

**Acceptable:** the State was never actually terminal, and the model was wrong. If reopening is a normal business flow (a document approval that can be revisited), then `APPROVED` has an outgoing `reopen` Transition and is simply not a Terminal State. Discovering this is a modelling correction, made deliberately, with the downstream consumers updated.

**Usually best:** a new Context. A return is a `Return` aggregate referencing the Order, with its own lifecycle. A re-requested Trip is a new Trip referencing the cancelled one. This preserves the original's terminality, keeps each lifecycle's history clean, and reflects the business reality that a return is not "more order," it is a different process with different States, actors, and timelines.

```mermaid
stateDiagram-v2
    state "Order lifecycle" as O {
        [*] --> Paid : capturePayment [authorised]
        Paid --> Shipped : ship [inventoryPicked]
        Shipped --> Delivered : confirmDelivery [carrierScan]
        Delivered --> [*]
    }
    state "Return lifecycle (separate Context)" as R {
        [*] --> ReturnRequested : requestReturn [withinReturnWindow]
        ReturnRequested --> ReturnApproved : approve [inspectionPassed]
        ReturnApproved --> Refunded : issueRefund [refundProcessed]
        ReturnRequested --> ReturnRejected : reject [outOfPolicy]
        Refunded --> [*]
        ReturnRejected --> [*]
    }
    O --> R : requestReturn creates a new Context
```

`Delivered` stays terminal. The return is a second machine, linked by a foreign key, with its own Terminal States. This is the shape used by every mature commerce platform, and the reason is exactly the one above: terminality is worth more than the convenience of one fewer aggregate.

### Archival and retention

Once terminal, a Context is a candidate for a different storage tier, and the decision has three inputs: how long the row must remain queryable at low latency, how long it must remain retrievable at all, and whether regulation forbids deletion.

For high-volume lifecycles, partitioning the Context table by termination time is the mechanism that makes retention cheap — dropping a partition is instantaneous, while deleting millions of rows is not. Note that this requires partitioning on a column that is only set at termination, which is why a `terminated_at` timestamp is worth having distinct from `updated_at`.

Cyclic machines with **no** Terminal State — the traffic light and the vending machine — deserve explicit mention, because they break every assumption in this chapter. A traffic light never terminates; it cycles indefinitely. Its `transition_log` grows without bound at a fixed rate (a light changing every 40 seconds produces ~790k rows per year), and there is no termination event to trigger archival. Such machines need time-based log partitioning and aggressive retention from day one, plus a decision about whether every Transition is even worth logging — for a traffic light the answer is usually no, and sampled or aggregated logging is the right choice. This is the one case where the [Transition Log](../09-transition-log-and-history/README.md) is deliberately incomplete.

## Model / Design

### Fields

Terminality is a property of a State, plus a small number of Context fields that only become meaningful at termination:

| Field | Type | Notes |
|---|---|---|
| `State.terminal` | boolean | Declared on the State; drives `isTerminal` checks and structural tests |
| `State.terminalityClass` | SUCCESS / CANCELLED / FAILED / ABANDONED | Groups Terminal States for reporting without collapsing them |
| `Context.terminatedAt` | Instant, nullable | Set exactly once, on entry to a Terminal State; the partition key for archival |
| `Context.terminalStatus` | Status, nullable | Denormalised copy; makes "final outcome" queryable after archival trims history |
| `Context.closureReason` | String, nullable | Sub-classification *within* one Terminal State (e.g. which cancellation reason) |
| `Context.deletedAt` | Instant, nullable | Orthogonal to the lifecycle; not a State |

`closureReason` is worth distinguishing from having more States. A cancellation reason of `RIDER_CHANGED_MIND` versus `WAITED_TOO_LONG` does not change any Transition or any Action — it is data. A cancellation *before* versus *after* driver assignment does change the fee Action, and is therefore expressed by different Transitions into the same `CANCELLED` State, distinguished in the Transition Log by which Transition was taken.

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [State](../03-state/README.md) | Terminal States are a subset | 0 outgoing Transitions |
| [Transition](../04-transition/README.md) | 1..* incoming, 0 outgoing | The zero-outgoing property *is* terminality |
| [Action](../07-action/README.md) | entry Actions on the Terminal State | Completion effects; may still be pending in the outbox |
| Pending timer | must be 0 | Every timer cancelled by an exit Action before arrival |
| [Transition Log](../09-transition-log-and-history/README.md) | complete and closed | No further appends |
| Successor Context | 0..1 | A return, a re-request — a new aggregate, not a reopening |

### Common mistakes

**One `CLOSED` State.** Destroys the discrimination every dashboard and payout process needs.

**An `ERROR` State that operators retry out of.** If there is a retry Transition, it is not terminal. Name it `FAILED_RETRYABLE` and give it outgoing Transitions honestly, or accept that retry means a new Context.

**Adding a Transition out of a Terminal State later.** Silently invalidates caches and archives. If reopening is real, the State was never terminal and the model must be corrected deliberately.

**`ARCHIVED` in the Status enum.** Confuses storage tier with lifecycle outcome and erases the original terminal Status.

**Leaving a timer scheduled.** The timer fires against a terminal Context. Harmless if the machine rejects it (which it will, structurally), but it produces a steady stream of rejections that mask real problems.

**Assuming terminal means all Actions succeeded.** A `COMPLETED` Trip may have an unfinished payment capture in the outbox. "Terminal" is about Transitions, not about effects.

**No `terminatedAt`.** Makes retention and archival queries scan on `updated_at`, which a late metadata edit can change, making partition boundaries unreliable.

## Code

Declaring terminality with its classification, and making the guarantee compiler-checked:

```java
package com.handbook.statemachine.domain.trip;

public enum TripStatus {
    REQUESTED(null),
    DRIVER_ASSIGNED(null),
    IN_PROGRESS(null),
    COMPLETED(TerminalityClass.SUCCESS),
    CANCELLED(TerminalityClass.CANCELLED),
    NO_DRIVERS_FOUND(TerminalityClass.ABANDONED),
    RIDER_NO_SHOW(TerminalityClass.ABANDONED),
    ABORTED(TerminalityClass.FAILED);

    private final TerminalityClass terminalityClass;

    TripStatus(TerminalityClass terminalityClass) {
        this.terminalityClass = terminalityClass;
    }

    public boolean isTerminal() { return terminalityClass != null; }

    public TerminalityClass terminalityClass() {
        if (terminalityClass == null) throw new IllegalStateException(this + " is not terminal");
        return terminalityClass;
    }
}

public enum TerminalityClass { SUCCESS, CANCELLED, FAILED, ABANDONED }
```

Terminality is enforced at the applier, before the Transition table is even consulted, so no Guard or configuration error can move a terminal Context:

```java
@Transactional
public TransitionOutcome apply(Trip trip, TripTrigger trigger) {
    if (trip.status().isTerminal()) {
        // Structural rejection: the guarantee is enforced here, not merely documented.
        throw new TerminalStateException(trip.id(), trip.status(), trigger.type());
    }
    // ... normal lookup, Guard, Actions as in Chapter 7
}
```

Recording termination once, in the Context:

```java
void applyTransition(TripStatus to, Instant at) {
    this.status = to;
    this.statusChangedAt = at;
    this.version++;
    if (to.isTerminal()) {
        if (this.terminatedAt != null) {
            throw new IllegalStateException("Trip " + id + " already terminated");
        }
        this.terminatedAt = at;
    }
}
```

The structural test that keeps the promise honest across refactors — this is the test that fails when someone adds a `reopen` Transition:

```java
@Test
void noTerminalStateHasAnOutgoingTransition() {
    for (TripStatus s : TripStatus.values()) {
        if (s.isTerminal()) {
            assertThat(machine.permittedTriggers(s))
                .as("Terminal State %s must have no outgoing Transitions", s)
                .isEmpty();
        }
    }
}

@Test
void everyTerminalStateIsReachable() {
    Set<TripStatus> reachable = reachableFrom(TripStatus.REQUESTED);
    for (TripStatus s : TripStatus.values()) {
        if (s.isTerminal()) {
            assertThat(reachable).contains(s);   // an unreachable Terminal State is dead code
        }
    }
}

@Test
void noTimerRemainsScheduledAfterTermination() {
    Trip trip = givenTripIn(TripStatus.DRIVER_ASSIGNED);   // has an arrival timer
    transitions.handle(cancel(trip));
    assertThat(timers.pendingFor(trip.id())).isEmpty();    // exit Action cancelled it
}
```

## Database

```sql
CREATE TABLE trips (
    id             UUID PRIMARY KEY,
    status         VARCHAR(32) NOT NULL,
    version        BIGINT      NOT NULL DEFAULT 0,
    -- Set exactly once, on entry to a Terminal State.
    terminated_at  TIMESTAMPTZ,
    closure_reason VARCHAR(48),
    deleted_at     TIMESTAMPTZ,               -- orthogonal to the lifecycle
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT trips_status_valid CHECK (status IN
        ('REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS',
         'COMPLETED','CANCELLED','NO_DRIVERS_FOUND','RIDER_NO_SHOW','ABORTED')),

    -- terminated_at is set if and only if the status is terminal.
    CONSTRAINT trips_terminated_consistency CHECK (
        (status IN ('COMPLETED','CANCELLED','NO_DRIVERS_FOUND','RIDER_NO_SHOW','ABORTED'))
        = (terminated_at IS NOT NULL))
);

-- Active Contexts only: the operational working set, kept small by excluding terminals.
CREATE INDEX idx_trips_active ON trips (status, status_changed_at)
    WHERE terminated_at IS NULL;

-- Reporting by outcome and termination time.
CREATE INDEX idx_trips_terminated ON trips (status, terminated_at DESC)
    WHERE terminated_at IS NOT NULL;
```

The biconditional `CHECK` is the schema-level expression of terminality: it is impossible to have a terminal Status without a termination timestamp, or a timestamp without a terminal Status. Cheap, and it catches the code path that sets one and forgets the other.

The partial index on `terminated_at IS NULL` is the highest-value index in a mature lifecycle table. In a system where 99% of Trips are historical, the operational queries — "what is stuck," "what needs a timer," "what is a dispatcher looking at" — only touch the 1%, and a partial index makes those queries scale with the active set rather than with total history.

Enforcing terminality at the storage layer, as a defence against any code path that bypasses the applier:

```sql
CREATE OR REPLACE FUNCTION forbid_terminal_status_change() RETURNS trigger AS $$
BEGIN
    IF OLD.terminated_at IS NOT NULL AND NEW.status <> OLD.status THEN
        RAISE EXCEPTION 'Trip % is terminal in status % and cannot transition to %',
            OLD.id, OLD.status, NEW.status;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trips_terminal_immutable
    BEFORE UPDATE ON trips
    FOR EACH ROW EXECUTE FUNCTION forbid_terminal_status_change();
```

This permits updating other columns on a terminal row (a support annotation, a `deleted_at`) while making the Status itself immutable. It is the strongest available statement of the guarantee, and it converts a class of silent data corruption into a visible error.

Archival by partition, for high-volume Contexts:

```sql
-- Terminal Trips move to a partitioned archive; the current table stays small.
CREATE TABLE trips_archive (LIKE trips INCLUDING DEFAULTS INCLUDING CONSTRAINTS)
    PARTITION BY RANGE (terminated_at);

CREATE TABLE trips_archive_2026_07 PARTITION OF trips_archive
    FOR VALUES FROM ('2026-07-01') TO ('2026-08-01');

WITH moved AS (
    DELETE FROM trips
     WHERE terminated_at < now() - INTERVAL '90 days'
    RETURNING *
)
INSERT INTO trips_archive SELECT * FROM moved;
```

Partitioning the archive on `terminated_at` rather than `created_at` is deliberate: retention policy is expressed in terms of how long ago something *finished*, and a long-running Context created in January but finished in June must not fall into a January partition that has already been dropped.

Reporting that works only because Terminal States were kept distinct:

```sql
SELECT status,
       count(*)                                                AS trips,
       round(100.0 * count(*) / sum(count(*)) OVER (), 2)      AS pct,
       avg(terminated_at - created_at)                         AS avg_duration
  FROM trips
 WHERE terminated_at >= date_trunc('month', now())
 GROUP BY status
 ORDER BY trips DESC;
```

With one `CLOSED` State this query returns a single uninformative row.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Number of Terminal States | One `CLOSED` + reason column | One per outcome class | One per outcome; the field every query groups by must discriminate |
| Sub-classification | More States | `closure_reason` column | States when Transitions or Actions differ; column when only the label differs |
| Reopening | Transition out of terminal | New successor Context | New Context; preserves terminality and keeps histories clean |
| Terminality enforcement | Convention + Transition table | Applier check + DB trigger | All three; the table can be misconfigured, the applier can be bypassed |
| Archival | `ARCHIVED` Status | Storage tier, Status unchanged | Storage tier; `ARCHIVED` erases the outcome |
| Soft delete | A State | `deleted_at` column | Column; deletion is orthogonal to the lifecycle |
| Termination timestamp | Reuse `updated_at` | Dedicated `terminated_at` | Dedicated; partition boundaries must not move when metadata is edited |
| Cyclic machines | Pretend a Terminal State exists | Accept none, partition logs by time | Accept none and plan retention from day one |
| Active-set indexing | Full index on `status` | Partial index on `terminated_at IS NULL` | Partial; operational queries only ever touch active Contexts |

## Interview Angle

- "What are the Terminal States?" A single answer is a prompt to push: "the customer cancelled, no driver was found, and the rider never showed up — do those all mean the same thing to your finance team?"
- The reopening question is the best structural probe available. Candidates who add a Transition out of `COMPLETED` should be asked what breaks — the answer is every cache and report that trusted the State would never change.
- Asking whether terminal means "all effects finished" catches an over-confident reading. It does not: the outbox may still hold a pending payment capture.
- A candidate who mentions the partial index on active Contexts, or partitioning by termination time, is thinking about the table at scale rather than at prototype size.
- Cyclic machines are a good closing question: "your traffic light has no Terminal State — what does that change?" Unbounded log growth and no archival trigger are the expected answers.

## Key Takeaways

- Terminal means zero outgoing Transitions, and that structural fact is what licenses indefinite caching, final reporting, and archival.
- Most lifecycles need several Terminal States: success, voluntary termination, failure, abandonment. One `CLOSED` State destroys the distinction every consumer needs.
- Terminal is not inactive (which is leavable), not archived (a storage tier), and not soft-deleted (orthogonal).
- Reopening a terminal Context is almost always a new successor Context, not a new Transition out of the Terminal State.
- Enforce terminality in three places: the Transition table, an applier check, and a database trigger.
- Terminality guarantees no more Transitions, not that all Actions have succeeded — the outbox may still be working.
- Set a dedicated `terminated_at`; it is the archival partition key and the basis of the partial index that keeps operational queries fast.
- Cyclic machines have no Terminal State, which means unbounded Transition Log growth and no natural archival point.
- Next: [Transition Log and History](../09-transition-log-and-history/README.md) covers the durable record of how a Context reached its current State.
