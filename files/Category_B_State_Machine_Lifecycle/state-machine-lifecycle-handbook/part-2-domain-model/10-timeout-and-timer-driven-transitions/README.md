# Timeout and Timer-Driven Transitions

> The Trigger nobody sends: how elapsed time becomes a first-class member of the domain model, and why a State whose exit depends on someone else needs a clock.

**Depends on:** [Trigger and Event](../06-trigger-and-event/README.md), [Action](../07-action/README.md), [Transition](../04-transition/README.md), [Terminal State](../08-terminal-state/README.md), [Transition Log and History](../09-transition-log-and-history/README.md)
**Used by:** [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md), [State Machines Consolidated](../12-state-machines-consolidated/README.md), [Part III — Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md), [Part IV — Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)

## Core Idea

Every other Trigger has a sender: a rider taps a button, a payment service publishes a fact. A timer Trigger has none — the stimulus is that nothing happened for long enough, and the only party who noticed is a clock. That makes the timer the one Trigger the domain must *arm for itself*, which turns durations, deadlines, and expiry policies into domain model elements with the same standing as States and Guards. A `PendingTimer` is the durable record of an intention the domain has about the future.

## Concept

### Where the timer belongs in the model

The temptation is to treat timers as infrastructure: a scheduler bolted on the side, a cron job that sweeps for stale rows. That framing loses the two facts that matter. First, *the duration is a business rule* — five minutes to find a driver, thirty seconds to enter a PIN, forty-five seconds of green — set by product or safety engineering, versioned, A/B tested, and regulated. Second, *the resulting Transition is an ordinary Transition* with a from-State, a to-State, a [Guard](../05-guard/README.md), and [Actions](../07-action/README.md), indistinguishable in the Transition Log from one a user caused except for its `triggerMode = TIMER`.

So the model gains one entity and one obligation. The entity is the `PendingTimer`: an armed intention, addressed at one Context, that will produce a Trigger at a stated instant unless something supersedes it. The obligation is that arming and cancelling are Actions of the Transitions that enter and leave a State — never a separate bookkeeping step that a new code path can forget.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip / arm noDriverTimeout(5m)
    Requested --> DriverAssigned : assignDriver [driverAvailable] / cancel noDriverTimeout, arm pickupTimeout(10m)
    Requested --> NoDriversFound : noDriverTimeout (timer) [status still Requested]
    DriverAssigned --> InProgress : startTrip [driverAtPickup] / cancel pickupTimeout
    DriverAssigned --> RiderNoShow : pickupTimeout (timer) [driverWaitedFullWindow]
    InProgress --> Completed : completeTrip [atDropoff]
    Completed --> [*]
    NoDriversFound --> [*]
    RiderNoShow --> [*]
```

Two of this machine's five Terminal States exist *only* because of timers. Delete the timer Triggers and `NO_DRIVERS_FOUND` and `RIDER_NO_SHOW` become unreachable, and the two States they replaced — `Requested` and `DriverAssigned` — become permanent parking lots for Trips whose counterparty never showed up. That is the practical argument for treating time as domain: the timer is not an optimisation on top of the lifecycle, it is a load-bearing part of its topology.

### Five kinds of time-driven Transition

They are frequently lumped together and should not be, because their expected behaviour, their alerting, and their tolerance for lateness differ.

| Kind | Expected to fire? | Duration source | Lateness tolerance | Example |
|---|---|---|---|---|
| **Timeout** (escape hatch) | No — the normal path cancels it | Product policy | High: a minute late is invisible | `noDriverTimeout` after 5 min in `Requested` |
| **Phase timer** (scheduled progression) | Yes — it *is* the normal path | Safety/engineering spec | None: late means an outage | `greenPhase` 45 s, then `Yellow` |
| **Deadline** (absolute instant) | Depends | Calendar, contract | Low: legally meaningful | Invoice `dueAt`, offer `expiresAt` |
| **Renewal** (recurring) | Yes, repeatedly | Billing cycle | Low: money is involved | Subscription renews monthly |
| **Dwell alert** (no Transition) | No | Operational SLA | High | Trip in `IN_PROGRESS` > 4 h → page an operator |

The dwell alert is the one worth naming explicitly because it is routinely modelled wrong. "Alert an operator if a Trip runs over four hours" does not change the State, so it must not be a Transition; if it is written as one, the machine grows a `SUSPICIOUS` State that nothing else in the system knows how to leave. A timer that fires an Action without a State change is legitimate, and the model should permit it — a `PendingTimer` whose `trigger` maps to a Transition with `from == to` and `kind = INTERNAL` (see [Transition](../04-transition/README.md)), or, more cleanly, whose effect is an Action-only notification.

Renewals differ from every other kind in that they are *self-rearming*: firing the timer schedules the next one. That makes them the only kind where a lost timer is unrecoverable without a reconciliation sweep, because there is no later timer to catch up — the chain simply ends. Recurring lifecycles therefore need a periodic "find subscriptions whose next renewal is missing" query in addition to the timer table.

### The rule that catches most stuck lifecycles

> Any non-Terminal State whose exit depends on a party the system does not control needs a time-driven escape edge.

"Does not control" covers a human (waiting for a rider to confirm), an external service (waiting for a payment host reply), and a physical device (waiting for a dispenser to report success). All three can fail silently — the human closes the app, the host drops the connection, the motor jams — and in every case the Context is left in a State with no reachable exit even though its transition table is not obviously wrong.

This is the single highest-yield audit in lifecycle design, and it is mechanical:

```mermaid
flowchart TD
    S["For each non-Terminal State"] --> Q1{"Are all outgoing Triggers<br/>caused by parties we control?"}
    Q1 -->|Yes| OK["No timer required"]
    Q1 -->|No| Q2{"Is there an outgoing<br/>TIMER Trigger?"}
    Q2 -->|Yes| OK2["Escape edge exists.<br/>Check its duration is defensible."]
    Q2 -->|No| BUG["Latent stuck State.<br/>Contexts will accumulate here."]
```

Running it on the seed domains produces the timer inventory that the rest of the design hangs off — and writing that inventory down *before* implementation is what makes the missing rows visible.

| Context | State awaiting an uncontrolled party | Escape timer | Fires into |
|---|---|---|---|
| `Trip` | `REQUESTED` (waiting for any driver) | `noDriverTimeout` 5 min | `NO_DRIVERS_FOUND` |
| `Trip` | `DRIVER_ASSIGNED` (waiting for the rider) | `pickupTimeout` 10 min | `RIDER_NO_SHOW` |
| `VendingMachine` | `HAS_MONEY` (waiting for a selection) | `sessionTimeout` 60 s, rearmed per coin | `IDLE`, refunding the balance |
| `VendingMachine` | `DISPENSING` (waiting for the motor) | `dispenseTimeout` 8 s | `OUT_OF_SERVICE` |
| `ATM` | `CARD_INSERTED` (waiting for PIN entry) | `pinEntryTimeout` 30 s | `IDLE`, ejecting the card |
| `ATM` | `AUTHENTICATED` (waiting for a host reply) | `hostReplyTimeout` 15 s | reversal path |
| `TrafficLight` | every State (nothing else drives it) | phase timers | the next colour |

The traffic light is the limiting case: *all* of its Transitions are timer-driven, so its entire topology is a chain of phase timers with a small number of event-driven interruptions (emergency preemption, a sensor demanding a phase extension). A machine like that has no timeouts at all — every timer is expected to fire, and a timer that does not fire is the outage.

### Relative durations and absolute deadlines are different fields

A timeout is *relative*: five minutes from entering the State. A deadline is *absolute*: 23:59 on the invoice due date, in the customer's timezone. Storing both as a computed `fire_at` timestamp works for the first and quietly corrupts the second.

The difference shows up on three occasions. When the policy changes — reducing the search window from 5 to 3 minutes should shorten *live* timers, which requires knowing the duration and the arming instant, not just the resulting instant. When the clock shifts — a deadline of "end of the third business day" crossing a DST boundary or a public holiday is not `armed_at + 72h`. And when a Context is suspended — a paused workflow should not consume its relative timeout while paused, but an absolute contractual deadline should keep running.

The model therefore stores the *intent* alongside the computed instant: `duration_ms` for relative timers, `deadline_at` plus a timezone for absolute ones, and `fire_at` as the derived comparison key. Recomputing `fire_at` from intent is then always possible; recovering intent from `fire_at` is not.

### A timer expresses an intention about a State the Context may have left

This is the defining hazard of the whole chapter, and it is a *domain* observation before it is an engineering one. A timer armed at 10:00 says "if this Trip is still waiting for a driver at 10:05, give up." Five minutes later the world has moved: a driver accepted, the rider cancelled, or the Trip finished. The timer's Trigger is only meaningful *relative to the State it was armed in*.

The model captures this by making the arming State part of the timer's identity: `expected_status` and `expected_version`. A firing whose fence does not match is not an error and not an Invalid Transition — it is a **superseded** timer, and the correct outcome is to discard it and record a metric. Fencing is what makes cancellation an act of tidiness rather than a correctness requirement, which matters because cancellation is a write that can be lost while the timer's row cannot.

```mermaid
sequenceDiagram
    participant R as Rider app
    participant T as Trip Context
    participant P as PendingTimer
    participant C as Clock

    R->>T: requestTrip
    T->>P: arm noDriverTimeout(expected=REQUESTED, v=1, fire_at=10:05)
    Note over T: 10:02 assignDriver commits<br/>status=DRIVER_ASSIGNED, version=2
    T->>P: cancel noDriverTimeout (same transaction)
    C->>P: 10:05 — is anything due?
    P-->>C: nothing (cancelled)
    Note over P: had the cancel been lost, the fence<br/>(REQUESTED, v=1) vs (DRIVER_ASSIGNED, v=2)<br/>rejects it as SUPERSEDED — no Transition
```

`expected_version` is not redundant with `expected_status`. Cyclic machines re-enter States: a vending machine session that is cancelled and restarted is in `HAS_MONEY` again, so a stale timer from the previous session passes a Status-only fence and cuts the new session short. The version fence rejects it. Every machine that can return to a State it has already occupied needs both.

### Timer identity, duplicates, and the log

Timer delivery is at-least-once in every practical implementation, so a timer needs a stable `triggerId`. [Trigger and Event](../06-trigger-and-event/README.md) fixed the convention: `{contextId}:{timerName}:{scheduledFireAt}`, deterministic rather than random, so that a timer re-delivered after a crash carries the same identity and is recognised as a duplicate by the Transition Log's unique index on `(context_id, trigger_id)`.

Note the consequence for rearming. A vending machine session timeout rearmed on each coin produces several timers with the same `contextId` and `timerName` but different `scheduledFireAt`, hence different identities — correct, because they are genuinely different intentions. A re-delivery of one of them collides with itself — also correct.

Fired timers appear in the Transition Log like any other Transition, with `triggerMode = TIMER` and `actor = system:timer`. Superseded and cancelled timers do not: nothing happened to the Context, so nothing belongs in the log. This is the same boundary [Chapter 9](../09-transition-log-and-history/README.md) drew for Guard denials.

## Model / Design

### Purpose and responsibilities

`PendingTimer` exists to make a future intention durable, inspectable, and cancellable. Its responsibilities are exactly four: hold the instant at which a named Trigger becomes due; hold the fence describing the State the intention was formed in; hold enough of the original intent (duration or deadline) to be recomputed if policy changes; and expose its own lifecycle so operators can answer "what is about to happen to this Context?"

It is deliberately *not* responsible for firing itself, for retry policy, or for knowing whether the resulting Transition is legal. Firing is the scheduler's job ([Part III](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md)); legality is the transition table's.

### Fields

| Field | Type | Required | Notes |
|---|---|---|---|
| `id` | UUID | Yes | Row identity; also the dedupe key for a re-delivered firing |
| `contextId` | UUID | Yes | The single Context this intention is aimed at |
| `contextType` | String | Yes | Present when one table serves several machine types |
| `timerName` | String | Yes | Domain name (`noDriverTimeout`), stable across duration changes |
| `trigger` | TriggerType | Yes | The Trigger produced on firing |
| `kind` | TIMEOUT / PHASE / DEADLINE / RENEWAL / ALERT | Yes | Drives alerting: a `PHASE` timer that never fires is an incident |
| `expectedStatus` | Status | Yes | Fence: the State the timer was armed in |
| `expectedVersion` | long | Yes | Fence: the Context `version` at arming; catches State re-entry |
| `armedAt` | Instant | Yes | When the intention was formed |
| `durationMs` | long | No | Relative intent; null for absolute deadlines |
| `deadlineAt` | Instant | No | Absolute intent; null for relative timeouts |
| `timezone` | String | No | Required with `deadlineAt` when the deadline is calendar-shaped |
| `fireAt` | Instant | Yes | Derived comparison key; recomputable from intent |
| `status` | PENDING / CLAIMED / FIRED / CANCELLED / SUPERSEDED / FAILED | Yes | The timer's own small lifecycle |
| `armedBySequenceNo` | long | No | The Transition Log entry that armed it — the audit link |
| `payload` | JSONB | No | Small facts the resulting Trigger needs (e.g. `refundCents`) |

`timerName` and `trigger` are separate on purpose. Two different timers can produce the same Trigger from different States (`abortSession` armed in `CARD_INSERTED` and in `AUTHENTICATED`), and metrics, dashboards, and duration configuration are keyed on the name, not the Trigger.

The timer's own lifecycle is itself a small state machine, which is a useful sanity check on the whole book's thesis:

```mermaid
stateDiagram-v2
    [*] --> Pending : arm [inTransitionTransaction]
    Pending --> Claimed : claim [fireAt <= now]
    Claimed --> Fired : fenceMatches
    Claimed --> Superseded : fenceFails
    Claimed --> Pending : transientError [attempts < max]
    Claimed --> Failed : transientError [attempts >= max]
    Pending --> Cancelled : cancel [supersedingTransition]
    Claimed --> Cancelled : cancel [supersedingTransition]
    Fired --> [*]
    Cancelled --> [*]
    Superseded --> [*]
    Failed --> [*]
```

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [Context](../02-context/README.md) | 1 Context → 0..* timers, at most one live per `timerName` | Owned child; armed and cancelled in the Context's transaction |
| [State](../03-state/README.md) | 1 State → 0..* timer definitions | A State's entry Action arms them; its exit Action cancels them |
| [Transition](../04-transition/README.md) | 1 timer → 1 Transition | The firing selects a Transition by `(expectedStatus, trigger)` |
| [Trigger](../06-trigger-and-event/README.md) | 1 firing → 1 Trigger | `triggerMode = TIMER`, `triggerId` deterministic |
| [Transition Log](../09-transition-log-and-history/README.md) | 1 firing → 0..1 entry | Only *fired* timers append; superseded ones do not |
| [Terminal State](../08-terminal-state/README.md) | 0 live timers | Termination requires every timer cancelled |

The "at most one live timer per `(contextId, timerName)`" rule is a domain invariant, not a storage detail: two live session timeouts mean the session ends at an unpredictable moment. It is worth enforcing in the schema, because the code path that violates it is always a rearm that forgot to cancel.

### Where arming and cancelling are declared

On the State, not on each edge. A State that arms a timer on entry and cancels it on exit gets correct behaviour for every edge in and out of it, including edges added years later — which is precisely the failure the entry/exit distinction in [Action](../07-action/README.md) exists to prevent.

```text
State REQUESTED
  onEntry: arm(noDriverTimeout, TIMEOUT, 5 min)
  onExit:  cancel(noDriverTimeout)

State DRIVER_ASSIGNED
  onEntry: arm(pickupTimeout, TIMEOUT, 10 min)
  onExit:  cancel(pickupTimeout)

State GREEN
  onEntry: arm(greenPhaseExpired, PHASE, config.greenDuration)
  onExit:  cancel(greenPhaseExpired)
```

Declaring the arm on the *incoming edge* instead is the classic leak: `REQUESTED` is entered both by `requestTrip` and by `driverCancels` (reassignment), and the second path is the one that forgets the timer, producing Trips that wait for a driver forever.

### Common mistakes

**No escape timer on a State that waits for someone else.** Contexts accumulate silently; the bug is discovered as a support-ticket pattern months later.

**Arming a timer outside the Transition's transaction.** A committed Transition with an unarmed timer is a permanently stuck Context. A timer is a database row and therefore *can* be transactional, so it must be — this is the deliberate exception to "Actions fire after commit."

**Relying on cancellation for correctness.** A lost cancel then expires a live Trip. Fence on `(expectedStatus, expectedVersion)` and treat cancellation as tidiness.

**Fencing on Status alone in a cyclic machine.** A stale timer from a previous excursion through the same State passes the fence and truncates the current one.

**Storing only `fire_at`.** Policy changes cannot be applied to live timers, calendar deadlines break across DST and holidays, and suspended Contexts consume their timeouts while suspended.

**Modelling a dwell alert as a State change.** Produces a State the rest of the system cannot interpret or exit.

**Treating a missed phase timer as an acceptable delay.** For timeouts, late is fine; for phase timers, late is an intersection stuck on green. The `kind` field exists so alerting can distinguish them.

**Leaving timers armed on entry to a Terminal State.** They fire, get rejected, and produce a permanent background stream of rejections that masks real ones ([Chapter 8](../08-terminal-state/README.md)).

**A random `triggerId` per firing.** Makes re-delivery after a crash indistinguishable from a new intention, so the Transition applies twice.

### Alternative models

**In-memory scheduler only** (`ScheduledExecutorService`, `setTimeout`). Correct for hard-real-time device deadlines — a dispenser jam must be detected in 8 seconds regardless of network conditions — and wrong for anything that must survive a restart, because the intention lives on a heap.

**Cache TTL as the timer** (a Redis key that expires). Attractive and subtly lossy: expiry notifications are best-effort, the intention is invisible to a support query, and the arming is not transactional with the State change.

**Periodic reconciliation sweep instead of timers** — scan for `status = 'REQUESTED' AND status_changed_at < now() - interval '5 minutes'`. Genuinely simpler, needs no timer table, and works well when the timeout is uniform per State and the table is small. It fails when durations vary per Context (a promotional Trip with a 10-minute window), when the sweep must be frequent enough that a full scan hurts, and when operators need to see what is scheduled. It remains an excellent *backstop* alongside a timer table, catching timers that were never armed.

**Delayed message queue.** The broker holds the intention. Scales effortlessly, cannot be cancelled or inspected, and caps the delay. Best as a supplement for very high-volume short timeouts.

These are mechanisms; choosing between them is [Part III's](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md) subject. The domain model's requirement is only that the intention be durable, fenced, and cancellable.

## Code

The domain declares durations; nothing about scheduling appears here.

```java
package com.handbook.statemachine.domain;

public enum TimerKind { TIMEOUT, PHASE, DEADLINE, RENEWAL, ALERT }

/** A State's declared intention about the future. Configuration, not a row. */
public record TimerSpec(
        String timerName,
        TripTrigger trigger,
        TimerKind kind,
        Duration duration          // null when the timer is an absolute deadline
) {
    public static TimerSpec timeout(String name, TripTrigger t, Duration d) {
        return new TimerSpec(name, t, TimerKind.TIMEOUT, d);
    }
    public static TimerSpec phase(String name, TripTrigger t, Duration d) {
        return new TimerSpec(name, t, TimerKind.PHASE, d);
    }
}
```

Timers are declared per State, so every edge into a State arms them and every edge out cancels them:

```java
public final class TripStateDefinitions {

    private static final Map<TripStatus, List<TimerSpec>> TIMERS = Map.of(
        TripStatus.REQUESTED, List.of(
            TimerSpec.timeout("noDriverTimeout", TripTrigger.NO_DRIVER_TIMEOUT, Duration.ofMinutes(5))),
        TripStatus.DRIVER_ASSIGNED, List.of(
            TimerSpec.timeout("pickupTimeout", TripTrigger.PICKUP_TIMEOUT, Duration.ofMinutes(10))),
        TripStatus.IN_PROGRESS, List.of(
            new TimerSpec("longTripAlert", TripTrigger.LONG_TRIP_ALERT,
                          TimerKind.ALERT, Duration.ofHours(4)))
    );

    public static List<TimerSpec> timersOnEntryTo(TripStatus status) {
        return TIMERS.getOrDefault(status, List.of());
    }
}
```

The armed row, carrying its fence and its intent:

```java
public record PendingTimer(
        UUID id,
        UUID contextId,
        String contextType,
        String timerName,
        String trigger,
        TimerKind kind,
        String expectedStatus,      // fence: the State it was armed in
        long expectedVersion,       // fence: catches re-entry in cyclic machines
        Instant armedAt,
        Long durationMs,            // relative intent
        Instant deadlineAt,         // absolute intent
        String timezone,
        Instant fireAt,             // derived from intent; the comparison key
        TimerStatus status,
        Long armedBySequenceNo,
        Map<String, Object> payload
) {
    public PendingTimer {
        if (durationMs == null && deadlineAt == null) {
            throw new IllegalArgumentException("a timer needs either a duration or a deadline");
        }
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }

    /** The deterministic Trigger identity: re-delivery collides with itself. */
    public String triggerId() {
        return contextId + ":" + timerName + ":" + fireAt.toEpochMilli();
    }

    /** A timer is only meaningful in the State it was armed in. */
    public boolean fenceMatches(String currentStatus, long currentVersion) {
        return expectedStatus.equals(currentStatus) && expectedVersion == currentVersion;
    }
}
```

Arming and cancelling as the entry and exit Actions of a Transition, inside its transaction:

```java
@Transactional
public void applyTransition(Trip trip, TransitionDefinition<TripStatus, TripTrigger> def,
                            TripTrigger trigger) {
    TripStatus from = trip.status();

    // Exit Actions of the State being left: cancel everything it armed.
    for (TimerSpec spec : TripStateDefinitions.timersOnEntryTo(from)) {
        timers.cancel(trip.id(), spec.timerName());
    }

    long sequenceNo = trip.transitionTo(def.to(), trigger);   // bumps version
    log.append(trip, def, trigger, def.guardName());

    // Entry Actions of the State being entered: arm its timers with the NEW version.
    for (TimerSpec spec : TripStateDefinitions.timersOnEntryTo(def.to())) {
        timers.arm(trip.id(), spec, trip.status().name(), trip.version(), sequenceNo);
    }
}
```

Three details are load-bearing. Cancellation happens before the mutation, because it needs the State being left. Arming happens after, because the fence must record the version the Context now has — arming with the pre-Transition version guarantees every timer is immediately superseded. And both sit inside the same `@Transactional` boundary as the Status change, so there is no window in which a Context is in a State whose timer was never armed.

The structural test that enforces the escape-edge rule, cheap and worth having in every lifecycle codebase:

```java
@Test
void everyStateAwaitingAnUncontrolledPartyHasATimerEscape() {
    for (TripStatus status : TripStatus.values()) {
        if (status.isTerminal() || !status.awaitsExternalParty()) continue;

        boolean hasTimerEdge = TripMachine.transitionsFrom(status).stream()
                .anyMatch(t -> t.trigger().mode() == TriggerMode.TIMER);

        assertTrue(hasTimerEdge,
            () -> status + " waits on a party we do not control and has no timer escape edge");
    }
}
```

## Database

```sql
CREATE TABLE pending_timer (
    id                   UUID PRIMARY KEY,
    context_id           UUID        NOT NULL,
    context_type         VARCHAR(48) NOT NULL,
    timer_name           VARCHAR(64) NOT NULL,
    trigger              VARCHAR(64) NOT NULL,
    kind                 VARCHAR(12) NOT NULL,
    expected_status      VARCHAR(32) NOT NULL,      -- fence
    expected_version     BIGINT      NOT NULL,      -- fence
    armed_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    duration_ms          BIGINT,                    -- relative intent
    deadline_at          TIMESTAMPTZ,               -- absolute intent
    timezone             VARCHAR(64),
    fire_at              TIMESTAMPTZ NOT NULL,      -- derived comparison key
    status               VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    armed_by_sequence_no BIGINT,
    payload              JSONB       NOT NULL DEFAULT '{}'::jsonb,

    CONSTRAINT pt_kind_valid CHECK (kind IN
        ('TIMEOUT','PHASE','DEADLINE','RENEWAL','ALERT')),
    CONSTRAINT pt_status_valid CHECK (status IN
        ('PENDING','CLAIMED','FIRED','CANCELLED','SUPERSEDED','FAILED')),
    -- Intent must be recoverable: a bare fire_at is not enough.
    CONSTRAINT pt_intent_present CHECK (duration_ms IS NOT NULL OR deadline_at IS NOT NULL),
    CONSTRAINT pt_timezone_with_deadline CHECK (deadline_at IS NULL OR timezone IS NOT NULL),

    -- Domain invariant: at most one live timer per Context per timer name.
    CONSTRAINT pt_one_live_per_name EXCLUDE (context_id WITH =, timer_name WITH =)
        WHERE (status IN ('PENDING','CLAIMED'))
);

-- The only hot read: what is due. Partial, so history never slows it down.
CREATE INDEX idx_pt_due ON pending_timer (fire_at) WHERE status = 'PENDING';

-- The cancellation path, and the "what is scheduled for this Context?" support query.
CREATE INDEX idx_pt_context ON pending_timer (context_id)
    WHERE status IN ('PENDING','CLAIMED');

-- Liveness per kind: a PHASE timer overdue is an incident, a TIMEOUT overdue is latency.
CREATE INDEX idx_pt_kind_due ON pending_timer (kind, fire_at) WHERE status = 'PENDING';
```

There is no foreign key to `trips(id)`, for the same reason [Chapter 9](../09-transition-log-and-history/README.md) omits one on the Transition Log: a single table serving several `context_type` values cannot have one, and an FK would block archiving a terminated Context.

The queries the model exists to support:

```sql
-- Applying a policy change to LIVE timers — only possible because intent is stored.
UPDATE pending_timer
   SET fire_at = armed_at + make_interval(secs => 180), duration_ms = 180000
 WHERE status = 'PENDING'
   AND timer_name = 'noDriverTimeout'
   AND duration_ms = 300000;

-- Cancellation, run inside the superseding Transition's transaction.
UPDATE pending_timer
   SET status = 'CANCELLED'
 WHERE context_id = $1 AND timer_name = ANY($2)
   AND status IN ('PENDING','CLAIMED');

-- Support visibility: "what is about to happen to this trip?"
SELECT timer_name, kind, fire_at, fire_at - now() AS in_
  FROM pending_timer
 WHERE context_id = $1 AND status IN ('PENDING','CLAIMED')
 ORDER BY fire_at;

-- Backstop sweep: Contexts in a timed State with NO live timer. Should return zero rows.
SELECT t.id, t.status, t.status_changed_at
  FROM trips t
 WHERE t.terminated_at IS NULL
   AND t.status IN ('REQUESTED','DRIVER_ASSIGNED')
   AND NOT EXISTS (
       SELECT 1 FROM pending_timer p
        WHERE p.context_id = t.id AND p.status IN ('PENDING','CLAIMED'));

-- How often is each timer actually needed? Cancelled/fired ratio tunes durations.
SELECT timer_name,
       count(*) FILTER (WHERE status = 'FIRED')      AS fired,
       count(*) FILTER (WHERE status = 'CANCELLED')  AS cancelled,
       count(*) FILTER (WHERE status = 'SUPERSEDED') AS superseded
  FROM pending_timer
 WHERE armed_at >= now() - INTERVAL '7 days'
 GROUP BY timer_name;
```

That last query is the feedback loop for duration tuning. A `noDriverTimeout` that fires 30% of the time is either too short or a signal of a supply problem; one that fires 0.01% of the time is decoration. A high `SUPERSEDED` count means cancellation is failing somewhere — the fence is doing its job, but something upstream is not.

Retention: `FIRED`, `CANCELLED`, and `SUPERSEDED` rows are history. Purge or partition them by `armed_at`; only `PENDING` and `CLAIMED` are operationally live, which is why every index above is partial.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Timer as domain or infrastructure | scheduler concern | modelled entity with declared durations | Domain. Durations are business rules and the escape edges are part of the topology. |
| Where arming is declared | on each incoming edge | on the State (entry/exit Action) | On the State; per-edge declarations leak the moment an edge is added. |
| Arming transactionality | after commit with other Actions | inside the Transition's transaction | Inside. A timer is a row and can be transactional; a committed Transition with no timer is a stuck Context. |
| Stale-firing safety | reliable cancellation | fence on `expectedStatus` + `expectedVersion` | Fence. Cancellation is a write that can be lost; the fence makes a stale timer harmless rather than wrong. |
| Fence strength | Status only | Status + version | Both, for any machine that can re-enter a State. |
| Stored intent | `fire_at` only | `fire_at` plus duration or deadline + timezone | Store intent. Policy changes and calendar deadlines are otherwise unrepresentable. |
| Dwell alerts | model as a State | Action-only timer, no State change | Action-only. An alert is not a lifecycle stage. |
| Uniform timeouts | timer row per Context | periodic sweep on `status_changed_at` | Sweep is fine for uniform durations and small tables; a timer table wins on per-Context durations and operator visibility. Keep the sweep as a backstop either way. |
| Hard real-time deadlines | shared timer table | in-process timer + durable backstop | In-process for device deadlines; a network stall must not stall a motor. |
| Renewal chains | rely on the chain | chain plus reconciliation query | Both. A lost renewal timer has no successor to recover it. |
| Alerting | one "timers are running" check | per-`kind` liveness | Per kind. An overdue `PHASE` timer is an outage; an overdue `TIMEOUT` is latency. |

## Interview Angle

- "What if the driver never accepts?" is the question that separates candidates who have run a lifecycle system from those who have drawn one. An answer with no time-driven edge means every State that waits on a human is a silent leak.
- The strongest single sentence available here is *a stale timer must be harmless, not wrong*. Candidates who only say "we cancel the timer" have built a system that expires live trips the first time a cancel is lost.
- Ask about a vending machine whose session timeout rearms on every coin. This surfaces the cyclic re-entry case that a Status-only fence cannot catch, and `expected_version` is the expected answer.
- Ask where the timer is armed. "In the same transaction as the Status change" plus the reason — a row can join a transaction, an SMS cannot — shows the candidate understands the outbox rationale rather than reciting it.
- Ask how a five-minute window is shortened to three minutes for timers already armed. Anyone storing only `fire_at` has to answer "we can't," which is the practical case for storing intent.
- Ask what happens to a timer when the Context reaches a Terminal State. "Cancelled by the exit Action" is right; "it fires and gets rejected" is tolerable but produces permanent rejection noise.
- Distinguishing timeouts from phase timers unprompted is a senior signal, because it implies having been paged for a scheduled Transition that did not happen.

## Key Takeaways

- A timer Trigger has no sender, so the domain must arm it for itself — which makes durations, deadlines, and expiry policies part of the domain model, not the infrastructure.
- Any non-Terminal State whose exit depends on a party the system does not control needs a time-driven escape edge. Auditing for this mechanically is the highest-yield lifecycle review there is.
- Five kinds of time-driven Transition need different treatment: timeouts (expected not to fire), phase timers (expected to fire), absolute deadlines, self-rearming renewals, and dwell alerts that change no State.
- Arm and cancel timers as the entry and exit Actions of a State, inside the Transition's transaction — cancel before the mutation, arm after it with the new version.
- Fence every timer on `(expectedStatus, expectedVersion)`. Cancellation is tidiness; the fence is correctness, and version fencing is mandatory for cyclic machines.
- Store the intent (`duration_ms`, or `deadline_at` plus timezone), not just the derived `fire_at`, or live timers cannot be re-priced and calendar deadlines break.
- Timer firings are at-least-once: derive `triggerId` deterministically from `{contextId}:{timerName}:{fireAt}` so re-delivery is recognised as a duplicate. Fired timers append to the Transition Log; superseded ones do not.
- Next: [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md) covers what happens when a State needs sub-states of its own.

## Further Reading

- David Harel, *Statecharts: A Visual Formalism for Complex Systems* (1987) — introduces timeout events (`tm(...)`) as first-class statechart notation, which is the formal ancestor of this chapter's `TimerSpec`.
- Temporal.io's documentation on durable timers — the clearest published treatment of why a timer must be a persisted intention rather than a heap entry.
