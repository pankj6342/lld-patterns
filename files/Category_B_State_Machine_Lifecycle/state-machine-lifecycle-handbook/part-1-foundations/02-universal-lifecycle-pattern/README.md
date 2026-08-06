# Universal Lifecycle Pattern

> Creation, a corridor of legal moves, and an ending: the three-part shape shared by every lifecycle, and the three topologies that shape can take.

**Depends on:** [Understanding State-Machine Systems](../01-understanding-state-machine-systems/README.md)
**Used by:** [Classification Framework](../03-classification-framework/README.md), [State Models](../04-state-models/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md)

## Core Idea

Every lifecycle has exactly three structural parts: a **creation** point that establishes the initial State, a **corridor** of non-terminal States connected by legal Transitions, and a **termination** — a Terminal State with no outgoing edges — except in the class of machines that deliberately never terminate. Naming these three parts separately matters because each has a distinct failure mode: creation can start an object in an unreachable or invalid State, the corridor can contain States from which no ending is reachable, and termination can be violated by a Transition that resurrects a finished object.

Lifecycles then differ along exactly one interesting axis: the *topology* of that corridor. It is linear (order fulfilment), cyclic (traffic light), or branching into multiple distinct endings (a trip that either completes or is cancelled). Almost every real system is a combination of the three.

## Concept

### The universal shape

```mermaid
stateDiagram-v2
    [*] --> Initial : create
    Initial --> Intermediate : advance [preconditions hold]
    Intermediate --> Intermediate : advance [more work remains]
    Intermediate --> TerminalSuccess : finish [work complete]
    Intermediate --> TerminalFailure : abort [unrecoverable]
    Initial --> TerminalFailure : abort
    TerminalSuccess --> [*]
    TerminalFailure --> [*]
```

`[*]` is a pseudo-state, not a State: it marks where the machine is entered and where it is left, and the Context never occupies it. This distinction is not pedantry. A Context in a persisted system is *created* directly into its Initial State inside the same transaction that creates the row; there is no observable instant at which a `Trip` row exists with no status. Treating `[*]` as a real State — for example by adding a `NEW` or `UNINITIALIZED` status value that no Trigger ever leaves behind — produces rows that are permanently stuck and invisible to every query filter written afterward.

### Creation: choosing the Initial State

The Initial State is a design decision, not a default. Three questions decide it.

**Is the object valid the moment it exists?** A `Trip` created by a rider tapping "request" is immediately meaningful: it has a rider, a pickup point, and a business obligation attached. Its Initial State is `Requested`. A `Draft` invoice, by contrast, exists before it means anything; its Initial State is a phase in which most Transitions are illegal and most fields are still null.

**Does creation itself fire an Action?** Entering `Requested` typically arms a matching search and a timeout. If entry Actions exist for the Initial State, creation is a Transition and must be treated as one — logged, versioned, idempotent — not as a bare `INSERT`. Systems that treat creation as "just persistence" end up with objects whose first entry Action never fired, which manifests as trips that sit in `Requested` forever because no matcher was ever notified.

**Can there be more than one Initial State?** Occasionally, yes, and it is legitimate. A `Subscription` created through a trial offer starts in `Trialing`; one created by an immediate paid signup starts in `Active`. Two entry edges, one machine. The alternative — a single Initial State plus an immediate auto-Transition — adds a State that exists for microseconds and clutters the log.

```mermaid
stateDiagram-v2
    [*] --> Trialing : signUpWithTrial [offerEligible]
    [*] --> Active : signUpPaid [paymentAuthorized]
    Trialing --> Active : trialEnded [paymentAuthorized]
    Trialing --> Cancelled : cancel
    Active --> PastDue : invoiceFailed
    PastDue --> Active : paymentRetrySucceeded
    PastDue --> Cancelled : dunningExhausted
    Active --> Cancelled : cancel
    Cancelled --> [*]
```

### The corridor: non-terminal States

A non-terminal State is one with at least one outgoing Transition. Two properties of the corridor are worth checking explicitly on every design, because both failures are common and both are silent.

**Reachability.** Every declared State must be reachable from an Initial State by some sequence of Triggers. An unreachable State is dead code that looks like a requirement — it appears in the enum, in the schema `CHECK` constraint, and in the status filter dropdown, and no object ever occupies it. Unreachable States usually appear when a State is added for a feature that was later cut, or when the only Transition into it was removed during a refactor.

**Liveness — can the object always still finish?** From every non-terminal State, at least one Terminal State must be reachable. A State from which no ending exists is a **trap**: objects fall in and accumulate forever, and because they are not in an error State, no alert fires. The classic instance is a `PendingManualReview` State whose only exit is a human action that is nobody's job. This is a requirements bug that a state diagram makes visible in seconds and that prose requirements hide indefinitely.

A useful sharper form of the liveness check: from every non-terminal State, is a Terminal State reachable *without requiring an actor who may never act*? A trip in `DriverAssigned` reaches `Completed` only if the driver acts. That is why the corridor also needs timer-driven escapes — a Transition triggered by elapsed time rather than by an actor. [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) develops the mechanism; the structural point here is that a corridor whose every edge depends on a cooperative external party has no liveness guarantee at all.

### Termination and the kinds of ending

A Terminal State has no outgoing Transitions. That is the whole definition, and it has one immediate consequence worth stating plainly: **there is no undo**. A refund does not move a `Charged` order back to `Authorized`; it is a new forward Transition into `Refunded`, and if `Charged` was terminal then the refund belongs to a different Context (a `Refund` aggregate) rather than to the order's own machine. Modelling "undo" as a backward edge is the most common way a lifecycle model loses its integrity, because it makes the Transition Log ambiguous: the same State appears twice with no way to know which visit produced which side effects.

Terminal States divide into kinds, and the kind matters for how the rest of the system treats the object:

| Terminal kind | Meaning | Typical downstream handling |
|---|---|---|
| **Success** | The lifecycle achieved its purpose | Revenue recognized, receipt issued, metrics counted as completed |
| **Cancellation** | Ended deliberately, before purpose achieved | Reversal/refund path, no revenue, counted against conversion |
| **Failure** | Ended involuntarily — unrecoverable error | Incident-visible, may require compensating Action, alertable |
| **Expiry** | Ended by elapsed time without action | Usually silent, high volume, drives retention cleanup |

Collapsing these into one `CLOSED` Terminal State is a recurring modelling error. It saves one enum value and destroys the ability to answer "how many trips ended badly?" without joining to a log and interpreting reasons. Conversely, splitting `Cancelled` into `CancelledByRider`, `CancelledByDriver`, and `CancelledBySystem` is usually over-modelling: the *kind* of ending is a State, but the *attribution* of it is a field (`cancelled_by`, `cancellation_reason`) on the Context. The test: if two candidate States have identical outgoing edges (none, since they are terminal) *and* identical effects on downstream systems, they are one State with a discriminating field.

### Three topologies

**Linear.** States advance in a fixed order; each non-terminal State has essentially one forward edge. Order fulfilment, document approval, and onboarding flows are linear. The design questions are about the cancellation corridor and about how far forward an object may skip.

```mermaid
stateDiagram-v2
    [*] --> Created : placeOrder
    Created --> Paid : paymentCaptured [amountMatches]
    Paid --> Packed : warehousePicked [allItemsAvailable]
    Packed --> Shipped : carrierAccepted
    Shipped --> Delivered : deliveryConfirmed
    Delivered --> [*]
    Created --> Cancelled : cancel
    Paid --> Cancelled : cancel [refundIssued]
    Packed --> Cancelled : cancel [refundIssued and stockReturned]
    Cancelled --> [*]
```

Note what the Guards on the cancellation edges are doing: they get progressively more expensive as the object advances, because more real-world work has to be undone. And past `Shipped` there is no cancel edge at all — the physical world has committed. This *narrowing cancellation corridor* is the defining feature of linear lifecycles and the thing to draw first when asked to design one.

**Cyclic.** The machine returns to previously occupied States indefinitely and has no Terminal State during normal operation. Traffic lights, media player sessions, and connection keep-alive loops are cyclic. The design questions shift entirely: reachability is trivial, liveness is meaningless, and what matters instead is *phase duration*, *safety invariants across concurrent machines*, and *how the cycle is entered and left for maintenance*.

```mermaid
stateDiagram-v2
    [*] --> Red : powerOn
    Red --> Green : timerElapsed [elapsed >= redDuration]
    Green --> Yellow : timerElapsed [elapsed >= greenDuration]
    Yellow --> Red : timerElapsed [elapsed >= yellowDuration]
    Red --> FlashingRed : enterMaintenance
    Green --> FlashingRed : faultDetected
    FlashingRed --> Red : maintenanceComplete
    FlashingRed --> [*] : powerOff
```

A cyclic machine still needs an exit, and it is almost never a "normal" ending — it is a degraded or maintenance mode, here `FlashingRed`. Designs that model only the happy cycle have no answer for "a lamp burned out" other than continuing to cycle a light nobody can see. The safety property that opposing directions are never simultaneously `Green` is *not* expressible in this single machine at all; it is a constraint across several machines, which is what makes intersections a composite-state problem rather than a per-light problem. [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) handles it.

**Branching-terminal.** Multiple genuinely different endings, reachable from several points in the corridor. Ride-hailing trips, payment authorizations, and background jobs are branching-terminal.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip
    Requested --> DriverAssigned : driverAccepted [driverAvailable]
    Requested --> Expired : searchTimeout [elapsed >= 120s]
    DriverAssigned --> InProgress : riderPickedUp [driverAtPickup]
    DriverAssigned --> Requested : driverCancelled [reassignAttemptsLeft]
    DriverAssigned --> Cancelled : riderCancelled
    InProgress --> Completed : dropoffConfirmed
    InProgress --> Cancelled : emergencyAbort
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Three endings, three different downstream meanings: `Completed` bills the rider, `Cancelled` may bill a cancellation fee, `Expired` bills nothing and feeds a supply-shortage metric. The `DriverAssigned → Requested` edge is the interesting one — a genuine backward Transition in the corridor, permitted because re-entering `Requested` is a legitimate repeat of a non-terminal phase, and Guarded by an attempt counter so it cannot loop forever. Backward edges into non-terminal States are fine; backward edges out of Terminal States are not.

### Real lifecycles combine topologies

Production machines are rarely purely one shape. A subscription is linear through signup, then cyclic through billing periods (`Active → PastDue → Active`), then branching-terminal at churn. An ATM session is cyclic at the machine level (`Idle → ... → Idle` forever) while each transaction inside it is a linear, branching-terminal sub-lifecycle. Recognizing that two nested lifecycles are present — a long-lived cyclic host and short-lived linear guests — is often the single insight that turns a tangled twelve-State diagram into two clean five-State diagrams.

## Model / Design

| | Linear | Cyclic | Branching-terminal |
|---|---|---|---|
| Terminal States | One primary success + cancellation corridor | None in normal operation; only degraded/off | Several, semantically distinct |
| Dominant Trigger kind | Command / external event | Timer | Mixed: event + timer |
| Key design question | How far can cancel reach? | What are phase durations and cross-machine safety rules? | What does each ending mean downstream? |
| Reachability risk | Low | Trivially satisfied | Moderate — rare endings often unreachable in practice |
| Liveness risk | High — trap States mid-corridor | Not applicable | High — Guards can block every ending |
| Log growth | Bounded, ~one row per State | Unbounded — needs retention/partitioning | Bounded |
| Examples | Order, approval workflow, onboarding | Traffic light, player session, connection loop | Trip, payment auth, job execution |

The log-growth row deserves emphasis: a cyclic machine's Transition Log grows forever at a fixed rate. A traffic light cycling every 90 seconds produces roughly a million Transitions per light per three years. Linear lifecycles can log everything indefinitely; cyclic ones need a retention policy decided at design time, not discovered when the table reaches a billion rows.

## Code

Terminal-ness is a property of the State, so it belongs on the State type rather than in a `Set` maintained elsewhere. Encoding the *kind* of ending alongside it lets downstream code switch exhaustively.

```java
package com.handbook.statemachine.foundations;

public enum TerminalKind { NOT_TERMINAL, SUCCESS, CANCELLATION, FAILURE, EXPIRY }

public enum TripStatus {
    REQUESTED(TerminalKind.NOT_TERMINAL),
    DRIVER_ASSIGNED(TerminalKind.NOT_TERMINAL),
    IN_PROGRESS(TerminalKind.NOT_TERMINAL),
    COMPLETED(TerminalKind.SUCCESS),
    CANCELLED(TerminalKind.CANCELLATION),
    EXPIRED(TerminalKind.EXPIRY);

    private final TerminalKind terminalKind;

    TripStatus(TerminalKind terminalKind) { this.terminalKind = terminalKind; }

    public TerminalKind terminalKind() { return terminalKind; }
    public boolean isTerminal() { return terminalKind != TerminalKind.NOT_TERMINAL; }
}
```

Downstream handling then becomes exhaustive rather than a chain of equality checks, and adding a Terminal kind breaks compilation at every place that must decide what to do about it:

```java
public BillingOutcome settle(Trip trip) {
    return switch (trip.status().terminalKind()) {
        case SUCCESS      -> billing.chargeFare(trip);
        case CANCELLATION -> billing.chargeCancellationFee(trip);
        case EXPIRY       -> BillingOutcome.nothingToBill(trip.id());
        case FAILURE      -> billing.compensate(trip);
        case NOT_TERMINAL -> throw new IllegalStateException(
                "settle called on non-terminal trip " + trip.id());
    };
}
```

The liveness property is worth asserting mechanically rather than trusting to review. A single graph walk over the declared edge set catches trap States before they reach production:

```java
/** Every non-terminal State must be able to reach some Terminal State. */
static void assertNoTrapStates(Map<TripStatus, Map<TripTrigger, TripStatus>> edges) {
    for (TripStatus from : TripStatus.values()) {
        if (from.isTerminal()) continue;
        Deque<TripStatus> frontier = new ArrayDeque<>(List.of(from));
        Set<TripStatus> seen = new HashSet<>();
        boolean canFinish = false;
        while (!frontier.isEmpty() && !canFinish) {
            TripStatus s = frontier.pop();
            if (!seen.add(s)) continue;
            if (s.isTerminal()) { canFinish = true; break; }
            frontier.addAll(edges.getOrDefault(s, Map.of()).values());
        }
        if (!canFinish) throw new IllegalStateException("Trap state: " + from);
    }
}
```

Run this as a unit test, not at startup. A trap State is a design defect, and design defects should fail the build.

## Database

Terminal-ness affects the schema in three places worth committing to early.

```sql
ALTER TABLE trips
    ADD COLUMN terminal_kind VARCHAR(16),
    ADD COLUMN terminated_at TIMESTAMPTZ,
    ADD CONSTRAINT trips_terminal_consistency CHECK (
        (status IN ('COMPLETED','CANCELLED','EXPIRED'))
        = (terminated_at IS NOT NULL));

-- Hot path: find work still in flight. Terminal rows dominate the table
-- within weeks, so the useful index excludes them entirely.
CREATE INDEX idx_trips_active
    ON trips (status, updated_at)
    WHERE status NOT IN ('COMPLETED','CANCELLED','EXPIRED');

-- Liveness monitoring: non-terminal objects that have stopped moving.
-- This query is the operational counterpart of the trap-state test.
SELECT status, count(*), min(updated_at) AS oldest
FROM trips
WHERE status NOT IN ('COMPLETED','CANCELLED','EXPIRED')
  AND updated_at < now() - INTERVAL '1 hour'
GROUP BY status
ORDER BY count(*) DESC;
```

Three decisions. The partial index on non-terminal rows is the single highest-value index on any lifecycle table: within months, the overwhelming majority of rows are terminal and never queried by the operational path, and a full index on `status` wastes most of its size on them. The `terminated_at` consistency constraint prevents the common drift where a row is marked terminal by one code path that forgets the timestamp and another that sets the timestamp without the status. And the stalled-object query should be a standing alert from day one, because it is the only way trap States and stuck objects become visible before customers report them.

For cyclic machines, add one more decision: the Transition Log for a cyclic Context must be range-partitioned by time and have an explicit retention window, because it grows without bound by construction. [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md) covers the partitioning scheme.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Distinguishing Terminal kinds | One `CLOSED` State vs. distinct `Completed`/`Cancelled`/`Expired` | Distinct States when downstream handling differs; a field when only attribution differs |
| Modelling "undo" | Backward edge to a prior State vs. new forward Transition | New forward Transition, always — backward edges make the log ambiguous |
| Multiple Initial States | One Initial State + auto-Transition vs. several entry edges | Several entry edges when the paths are genuinely different; auto-Transitions add noise States |
| Creation | Plain `INSERT` vs. a logged Transition from `[*]` | Logged Transition when the Initial State has entry Actions, which it usually does |
| Escaping a stuck corridor | Rely on actors vs. timer-driven expiry edges | Timer-driven edges — a corridor with no time-based escape has no liveness guarantee |
| Cyclic log retention | Keep forever vs. partition + expire | Partition and expire; unbounded growth is structural, not a scaling surprise |

## Interview Angle

- Drawing the diagram before writing any class is the expected opening move for a lifecycle question, and drawing `[*]` and the Terminal States explicitly signals that termination was considered rather than assumed.
- The strongest single question a candidate can ask themselves aloud: "from every State, can this object still finish?" It catches trap States and it demonstrates the reachability/liveness vocabulary without needing to name it academically.
- Interviewers frequently probe cancellation specifically — "can the user cancel after shipping?" — because it tests whether the candidate understands that the cancellation corridor narrows as real-world commitments accumulate, and that a cancel edge is only as legal as the compensating Action behind it.
- Being asked to design a traffic light after designing an order lifecycle is a deliberate topology switch. The correct response is to notice out loud that this machine has no Terminal State, that the dominant Trigger is a timer rather than a command, and that the interesting invariant is across machines rather than within one.
- Collapsing `Cancelled` and `Expired` into one State invites the follow-up "how do you report on supply shortages?" and has no clean answer.

## Key Takeaways

- Every lifecycle is creation → a corridor of non-terminal States → termination; each part has its own distinct failure mode.
- `[*]` is a pseudo-state. Never model it as a real status value; nothing ever occupies it.
- Two properties must be checked on every design: every State is reachable, and from every non-terminal State some Terminal State is reachable. The second failure — a trap State — is silent in production.
- Terminal States come in kinds (success, cancellation, failure, expiry) and the kinds should be distinct States when downstream handling differs.
- There is no undo out of a Terminal State; reversal is always a new forward Transition, sometimes on a different Context.
- Topology is the real axis of variation: linear (narrowing cancellation corridor), cyclic (no ending, unbounded log, cross-machine invariants), branching-terminal (several meaningful endings).
- Next: [Classification Framework](../03-classification-framework/README.md) turns these observations into the full set of axes along which state machines differ.
