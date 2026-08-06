# Interview Checklist

> A scannable pre-flight list: the vocabulary to use precisely, the questions to ask, the two diagrams to draw, the schema to sketch, and the things to say before being asked.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Follow-up Questions](../03-follow-up-questions/README.md), [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md)
**Used by:** [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)

## Core Idea

This chapter is deliberately dense. It is meant to be read in the ten minutes before an interview and used as a coverage check during one — not reasoned from. Every line links to the chapter that justifies it.

## Vocabulary: use these precisely

Misusing any of these pairs reads as not having built one of these systems. The right column is the misuse to avoid.

| Say | Do not say |
|---|---|
| **Context** — the object whose lifecycle this is (`Trip`, `Order`, `VendingMachine`) | "the state machine" when meaning the object |
| **State** — one discrete condition that fully determines which Triggers are legal | "status" for the in-memory concept |
| **Status** — the persisted/projected label; the `status` column | "state" for a customer-facing label, or a `state` column |
| **Transition** — a named move: source, Trigger, Guard, target, Action | "event" for the move itself |
| **Trigger / Event** — the *request* for a Transition | "transition" for the stimulus; a Trigger can be refused |
| **Guard** — a pure boolean precondition, evaluated before any mutation | "validation"; validation examines only the payload |
| **Action** — a consequence of a *successful* Transition; cannot veto | "guard" for something that runs after the State changed |
| **Side effect** — an Action visible outside the process (cash, charge, email, publish) | "action" when the point is that a rollback will not undo it |
| **Invalid Transition** — no definition for `(State, Trigger)`, or the Guard failed | "illegal state"; the State is legal, the move is not |
| **Terminal State** — no outgoing Transitions; carries a `terminal_kind` | "final state" (reserved-word collision in Java examples) |
| **Stuck State** — non-terminal with no reachable exit; a bug | Terminal State; one is designed, the other is an accident |
| **Composite / Hierarchical State** — contains a nested machine | "parent state" for a taxonomy grouping with no shared behavior |
| **Transition Log / History** — append-only, gapless `sequence_no`, per Context | "audit log" when the specific artifact is meant |
| **Idempotent Transition** — same resulting State, Action fires at most once | "retryable"; retryable means try later, idempotent means safe now |
| **Version** — optimistic-locking counter on the Context row | the Log's `sequence_no`, which counts applied Transitions |

Canonical definitions: [Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md). Two distinctions carry the most weight: **Guard versus Action** is deciding versus doing (a condition found inside an Action is a Guard that ran too late), and **idempotent versus retryable** are independent properties.

## Questions to ask the interviewer

Ask the first four always; the rest as the design takes shape.

- **What are the distinct conditions this object can be in, and does its allowed behavior actually differ between them?** Decides whether this is a machine at all or an enum column ([Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)).
- **For each move: is it a user command, a fact from another system, or a deadline expiring?** The single highest-leverage question, because it determines API surface, consumer design, and whether a scheduler plus a sweep is needed.
- **Which endings exist, and are they different endings?** Success, cancelled, and failed are three `terminal_kind` values that billing, compensation, and metrics all branch on.
- **What must be true before each move is allowed, and where does that fact come from?** Produces the Guards, and reveals immediately whether Guards need remote data (which would break replay determinism).
- **What visibly happens to the outside world on each move** — cash dispensed, card charged, email sent, event published?
- **Can two actors request a move on the same object at the same time?** Names the race sites, which are States with outgoing Transitions from two different Trigger sources.
- **Will anyone need to know how an object reached its current Status?** If yes — and it is always yes — the Transition Log is in scope from day one.
- **Can this object's lifecycle be reconfigured without a deploy?** Decides whether the machine definition is code or versioned data.
- **How many objects, and what is the peak rate of moves per single object?** Contention is per aggregate; the global number alone is not answerable.
- **What is explicitly out of scope** — the physical hardware layer, the payment gateway internals, the reporting warehouse.

## The model to draw

Two diagrams, in this order, and then refer back to them instead of redrawing.

### 1. The lifecycle — `stateDiagram-v2`, every edge labelled

Every edge carries its Trigger, and its Guard in square brackets. An unlabelled edge is a wasted diagram.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestRide [noActiveTripForRider]
    Requested --> DriverAssigned : assignDriver [driverAvailable and acceptedWithinSla]
    Requested --> Cancelled : matchingTimeout [elapsed >= 120s]
    Requested --> Cancelled : cancel [requesterIsRider]
    DriverAssigned --> Requested : driverCancelled [reassignAttempts < 3]
    DriverAssigned --> Cancelled : driverCancelled [reassignAttempts >= 3]
    DriverAssigned --> Cancelled : cancel [requesterIsRider]
    DriverAssigned --> InProgress : startTrip [driverWithin100mOfPickup]
    InProgress --> Settling : completeTrip [vehicleWithin200mOfDropoff]
    Settling --> Completed : fareCaptured [chargeSucceeded]
    Settling --> ManualReview : settlementUnresolved [attempts exhausted]
    InProgress --> Cancelled : cancel [requesterIsSupport and safetyIncidentLogged]
    Completed --> [*]
    Cancelled --> [*]
    ManualReview --> [*]
```

Four things to say aloud while drawing it:

- `Settling` exists because charging the card is an externally visible Action; it converts an invisible crash window into an indexed query ([Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)).
- `cancel` is one Trigger name and four distinct Transitions, disambiguated by origin State, with different Guards and different Actions (fee versus no fee).
- `reassignAttempts` is a **column with a threshold Guard**, not three States.
- Three Terminal States with different `terminal_kind`, not one `CLOSED`.

### 2. The Transition — `sequenceDiagram`, showing where each safety mechanism sits

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant API as TripController
    participant SVC as TripTransitionService
    participant DB as Postgres
    participant DISP as OutboxDispatcher
    participant PAY as Payment service

    C->>API: POST /trips/42/transitions<br/>{trigger: COMPLETE}<br/>Idempotency-Key: k1
    API->>SVC: handle(Trigger)
    SVC->>DB: SELECT status, version FROM trips WHERE id=42
    SVC->>SVC: resolve Transition, evaluate Guard<br/>(facts gathered BEFORE the transaction)
    SVC->>DB: BEGIN
    SVC->>DB: INSERT transition_idempotency (42, k1) ON CONFLICT DO NOTHING
    SVC->>DB: UPDATE trips SET status='SETTLING', version=version+1,<br/>transition_deadline_at=now()+'2 min'<br/>WHERE id=42 AND status='IN_PROGRESS' AND version=7
    SVC->>DB: INSERT transition_log (seq=8, from=IN_PROGRESS, to=SETTLING, trigger_id=k1)
    SVC->>DB: INSERT transition_outbox (action=CHARGE_FARE, key='k1:CHARGE_FARE')
    SVC->>DB: COMMIT
    SVC-->>C: 200 {status: SETTLING, version: 8}
    DISP->>DB: claim outbox batch FOR UPDATE SKIP LOCKED
    DISP->>PAY: charge(trip42, key='k1:CHARGE_FARE')
    PAY-->>DISP: 200
    DISP->>SVC: fareCaptured Trigger -> SETTLING to COMPLETED
    Note over SVC,DB: If the process dies anywhere after COMMIT,<br/>the Trip is discoverably stuck in SETTLING<br/>past its deadline. The reaper probes PAY<br/>with the SAME derived key.
```

The four safety mechanisms are visible in one picture: the conditional `UPDATE` (concurrency), the dedup `INSERT` in the same transaction (idempotency), the outbox row (Action durability), and the deadline column (recovery detection).

## Schema to sketch

Four tables carry the whole design. Keep it this small on a whiteboard. Note: the column is `status`, never `state`.

```sql
CREATE TABLE trips (
    id                     UUID        PRIMARY KEY,
    rider_id               UUID        NOT NULL,
    status                 VARCHAR(32) NOT NULL,
    substatus              VARCHAR(32),                       -- only if hierarchical
    state_data             JSONB       NOT NULL DEFAULT '{}'::jsonb,
    reassign_attempts      INT         NOT NULL DEFAULT 0,     -- counter, not States
    terminal_kind          VARCHAR(16),                        -- SUCCESS|CANCELLED|FAILED
    transition_deadline_at TIMESTAMPTZ,                        -- set on entering SETTLING
    version                BIGINT      NOT NULL DEFAULT 0,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    terminated_at          TIMESTAMPTZ,
    CONSTRAINT trips_status_valid CHECK (status IN (
        'REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS','SETTLING',
        'COMPLETED','CANCELLED','MANUAL_REVIEW')),
    CONSTRAINT trips_terminal_consistent CHECK ((terminal_kind IS NULL) = (terminated_at IS NULL))
);

-- The single most valuable index: proportional to live work, not to all history.
CREATE INDEX idx_trips_live ON trips (status, created_at) WHERE terminal_kind IS NULL;
CREATE INDEX idx_trips_overdue ON trips (transition_deadline_at)
    WHERE transition_deadline_at IS NOT NULL AND terminal_kind IS NULL;

CREATE TABLE transition_log (
    id              BIGSERIAL   PRIMARY KEY,
    context_type    VARCHAR(64) NOT NULL,
    context_id      UUID        NOT NULL,
    sequence_no     BIGINT      NOT NULL,          -- gapless per Context; aligns with version
    transition_name VARCHAR(96) NOT NULL,          -- business-named, not FROM_TO
    from_status     VARCHAR(32),
    to_status       VARCHAR(32) NOT NULL,
    trigger_type    VARCHAR(96) NOT NULL,
    trigger_id      UUID,
    actor           VARCHAR(96),
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (context_type, context_id, sequence_no)
);

CREATE UNIQUE INDEX idx_log_trigger ON transition_log (context_type, context_id, trigger_id)
    WHERE trigger_id IS NOT NULL;                  -- duplicate Trigger detection

CREATE TABLE transition_outbox (
    id                      UUID PRIMARY KEY,
    context_id              UUID         NOT NULL,
    action_type             VARCHAR(64)  NOT NULL,
    derived_idempotency_key VARCHAR(256) NOT NULL UNIQUE,   -- 'k1:CHARGE_FARE'
    payload                 JSONB        NOT NULL,
    status                  VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    attempts                INT          NOT NULL DEFAULT 0,
    next_attempt_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_outbox_due ON transition_outbox (next_attempt_at) WHERE status = 'PENDING';

CREATE TABLE transition_idempotency (
    context_id        UUID         NOT NULL,
    idempotency_key   VARCHAR(200) NOT NULL,
    resulting_status  VARCHAR(32),            -- NULL while in flight
    resulting_version BIGINT,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at      TIMESTAMPTZ,
    PRIMARY KEY (context_id, idempotency_key)
);
```

Three points to make about the schema: the partial index on live Contexts is what keeps the operational index small when 98% of rows are terminal; `terminal_kind` is an enum rather than an `is_closed` boolean because billing and compensation branch on the kind; and `transition_name` is business-named because `trip.cancel-after-assignment` (fee charged) and `trip.abandon-after-reassign-limit` (no fee) both read `DRIVER_ASSIGNED → CANCELLED`.

The three queries that justify the whole schema:

```sql
-- "How did this Trip get here?"
SELECT sequence_no, transition_name, from_status, to_status, actor, occurred_at
  FROM transition_log
 WHERE context_type = 'Trip' AND context_id = $1 ORDER BY sequence_no;

-- "What is stuck?" — the reaper's query.
SELECT id, status, transition_deadline_at FROM trips
 WHERE terminal_kind IS NULL AND transition_deadline_at < now()
 ORDER BY transition_deadline_at FOR UPDATE SKIP LOCKED LIMIT 64;

-- "Do the snapshot and the log agree?" — reconciliation alerts, never auto-repairs.
SELECT t.id, t.version, max(l.sequence_no) AS log_seq
  FROM trips t JOIN transition_log l ON l.context_id = t.id AND l.context_type = 'Trip'
 GROUP BY t.id, t.version HAVING t.version <> max(l.sequence_no);
```

## Interfaces to write

Only these, and only if code is asked for.

```java
public sealed interface TripState permits Requested, DriverAssigned, InProgress, Settling, Completed, Cancelled, ManualReview {
    String status();
    TerminalKind terminalKind();     // null for non-terminal
}

public interface Guard<C, T> { GuardResult evaluate(C snapshot, T trigger); }

public record GuardResult(boolean satisfied, String reason, boolean retryable) { }

public interface TransitionTable<S, T> {
    Optional<TransitionRule<S, T>> resolve(S current, T trigger);
    Set<T> legalTriggers(S current);          // the runtime-inspectability method
}

public interface TransitionService<T> {
    TransitionResult apply(UUID contextId, T trigger, String idempotencyKey);
}
```

`legalTriggers` is the method that decides the representation argument: a transition table answers it in one line, and a State-pattern hierarchy needs it added to every State class ([State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)).

Exceptions, rooted at `StateMachineException`: `InvalidTransitionException` → `422`, `GuardFailedException` → `422` if permanent / `409` if retryable, `ConcurrentTransitionException` → `409`, `ContextNotFoundException` → `404`.

## Say these before being asked

Each one pre-empts a follow-up from [Chapter 3](../03-follow-up-questions/README.md).

- "The `status` column plus an append-only `transition_log`, both written in one transaction — history not captured can never be reconstructed."
- "The conditional `UPDATE` carries `WHERE status = ? AND version = ?`, so the Guard's premise is re-asserted at write time; on conflict I re-read and re-evaluate, three attempts, then `409`."
- "Guard facts are gathered before the transaction opens and reused across retries — no remote call inside a lock."
- "An Invalid Transition returns a typed error: `422` when it is permanently impossible from this State, `409` when it may become legal, and `200` only for an idempotent replay."
- "The idempotency key is client-supplied for repeatable Triggers and `(contextId, triggerType)` for Triggers that can fire at most once per lifecycle; the dedup row is inserted inside the Transition's transaction."
- "Externally visible Actions go to an outbox row in the same transaction, with a key derived as `triggerKey:ACTION_TYPE`, so at-least-once dispatch produces an effectively-once effect."
- "Every Transition with an external Action gets an intermediate State and a `transition_deadline_at`, so a crash mid-Transition is an indexed query rather than a customer complaint."
- "Unknown is not failed: the reaper probes the participant with the original derived key before deciding to resume, compensate, or escalate to `MANUAL_REVIEW`."
- "One service is the sole writer of this `status` column; everyone else emits events that my intake layer interprets into Triggers."
- "Timers are a latency optimization; correctness comes from a sweep that recomputes overdue deadlines from a column."
- "Retry counters are columns with threshold Guards, not States."
- "This is flat, because only two States share that edge — below the threshold where a resolution algorithm pays for itself."

## Red flags in your own answers

Catch these while speaking.

- Drawing boxes before asking whether behavior actually differs per State.
- A `state` column in the DDL, or using "state" and "status" interchangeably.
- An unlabelled edge on a `stateDiagram-v2`.
- A boolean flag beside `status` that appears in any Guard.
- `if (status == X) { setStatus(Y); save(); }` — read-check-write with an unconditional write.
- Returning `200` for a move that did nothing.
- "We make it idempotent" as a complete answer, with no key, no scope, and no mention of the Action.
- Naming a framework (Spring Statemachine, Temporal, Step Functions) before the requirement that justifies it.
- `PIN_ATTEMPT_1..3` or `DUNNING_RETRY_1..4` in the State list.
- A single `CLOSED` Terminal State covering success, cancellation, and failure.
- Two services writing the same `status` column.
- A Transition Log on the diagram that is never queried again.
- Calling the payment gateway inline from the transition service.
- Answering a throughput question without asking for the per-Context distribution.
- Building a full transition table for what is actually a display toggle — over-application is scored as a negative.

## Metrics to name

- **Count of Contexts per non-terminal Status**, alerted on the intermediate ones (`SETTLING`, `DISPENSING`) — a rising count there is a stalled dependency.
- **Contexts past `transition_deadline_at`** — a direct count of crash-window incidents.
- **Outbox depth and oldest `PENDING` age** — the Action-loss detector.
- **Dedup claims with `completed_at IS NULL`** older than a few minutes — processors that died mid-Transition.
- **Invalid Transition rate by `(from_status, trigger)`** — a spike names a broken client or a missing State.
- **Dwell time per State, p50/p99** — from the Transition Log; this is how a stuck State is found before customers find it.
- **`ConcurrentTransitionException` rate** — rising contention on specific Contexts.
- **Snapshot/log divergence count** — should be exactly zero; anything else is a bug or a manual `UPDATE`.
- **`MANUAL_REVIEW` arrival rate** — the honest measure of how often automation gave up.

## Related lifecycles in the sibling handbooks

The same vocabulary is consumed downstream, and naming that is a useful cross-domain signal: a `Reservation`'s `HELD → CONFIRMED → FULFILLED` lifecycle in [Category A's state machines chapter](../../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-2-domain-model/12-state-machines/README.md) and a `Delivery Attempt`'s `SCHEDULED → IN_FLIGHT → SUCCEEDED` lifecycle in [Category E's state machines chapter](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-2-domain-model/12-state-machines/README.md) are both configurations of the chain taught here — Context, State, Transition, Guard, Trigger, Action, Invalid Transition Handling, Persistence and Recovery.

## Key Takeaways

- Terminology precision is a scored signal: State/Status, Transition/Trigger, Guard/Action, Terminal/Stuck, idempotent/retryable.
- Four questions cover most of the ambiguity: do behaviors actually differ per State, what triggers each move (command/event/timer), which endings exist and of what kind, and what must be true before each move.
- Draw two diagrams — a fully labelled `stateDiagram-v2` and one `sequenceDiagram` of a single Transition — and reason against them rather than redrawing.
- Four tables are enough: the Context, `transition_log`, `transition_outbox`, `transition_idempotency`. The column is `status`, never `state`.
- Volunteer concurrency control, invalid-transition typing, idempotency keys, outbox dispatch, intermediate States with deadlines, and single-writer ownership before being asked.
- The partial index on live Contexts and `terminal_kind` as an enum are the two schema details that read as operational experience.
- Next: [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md) covers pacing, recovery from a wrong opening model, and using the chain as live scaffolding.
