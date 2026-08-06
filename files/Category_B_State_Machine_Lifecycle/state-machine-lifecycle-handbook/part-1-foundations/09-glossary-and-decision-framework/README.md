# Glossary and Decision Framework

> Part I's vocabulary in one place, and the ten-question procedure that turns any lifecycle requirement into a design.

**Depends on:** all of [Part I](../01-understanding-state-machine-systems/README.md) — this chapter consolidates it
**Used by:** every later part; [Part VII's Decision Tree](../../part-7-interview-guide/01-decision-tree/README.md) is the compressed interview form of this chapter

## Core Idea

Part I introduced a closed vocabulary and a causal chain. This chapter fixes the definitions so later parts can use them without re-explanation, and converts them into a repeatable ten-question procedure that produces a complete design from a requirements conversation.

The procedure is the practical payoff of the whole part. Answer the ten questions and the transition table, the schema, the exception hierarchy, and the concurrency strategy are all determined. Skip a question and the corresponding defect is predictable — the mapping from unanswered question to production incident is given below.

## Concept

### The canonical vocabulary

These definitions are binding for the rest of the book. The right-hand column names the confusion each definition exists to prevent.

| Term | Definition | Not to be confused with |
|---|---|---|
| **Context** | The object whose lifecycle is being modeled; it holds exactly one current State and delegates state-dependent behavior to it. Named after the domain noun — `VendingMachine`, `Trip`, `Order`, `ATM` | State. The Context is the *thing*; the State is its current condition |
| **State** | One discrete, named condition the Context can occupy, which fully determines which Triggers are legal at that moment | Status. State is the in-memory concept, possibly carrying its own data |
| **Status** | The persisted, user-facing label projected from the State — the `status` column. Two internal States may share one customer-visible Status | State. The column is a projection, not the concept |
| **Transition** | A named move from one source State to one target State, requested by a Trigger and permitted only if its Guard holds. Comprises five parts: source, Trigger, Guard, target, Action | Trigger. The Transition is the move; the Trigger is the request for it |
| **Trigger** / **Event** | The stimulus requesting a Transition — a command, an external event, or a timer firing. Imperative naming; carries `triggerId` and `firedAt` | Transition. A Trigger may be refused; a Transition, once applied, happened |
| **Guard** | A pure boolean precondition over (State, Context data, Trigger payload), evaluated before any mutation. Failing rejects the Transition with a typed result | Action, and input validation. A Guard cannot mutate; validation examines only the payload |
| **Action** | A consequence executed because a Transition succeeded — attached on exit from a State, on the Transition edge, or on entry to a State. Cannot veto | Guard. By the time an Action runs, the State has already changed |
| **Side effect** | An Action whose consequence is visible outside the process and is therefore not undone by a transaction rollback — cash dispensed, card charged, email sent, event published | Internal Action. Internal Actions commit and roll back with the transaction |
| **Invalid Transition** | An attempted Transition with no definition for the (source State, Trigger) pair, or whose Guard failed. Must be rejected with a typed error, never silently ignored | Illegal State. The State is legal; the requested move is not |
| **Terminal State** | A State with no outgoing Transitions. Carries a *kind*: success, cancelled, or failed | "Final" — avoided because `final` is a Java keyword |
| **Stuck State** | A non-terminal State with no reachable outgoing Transition in practice — the most common lifecycle bug, usually a missing timeout edge | Terminal State. A Terminal State is designed; a stuck State is an accident |
| **Composite** / **Hierarchical State** | A State containing a nested machine, used when several substates share entry/exit Actions or share an identical outgoing edge | Parent State. Composition is about shared behavior, not naming |
| **Transition Log** / **History** | The durable, append-only, per-Context ordered record of every applied Transition, with source and target Status, Trigger identity, actor, and timestamp | Audit log. The Transition Log is this book's specific artifact with a gapless `sequence_no` |
| **Idempotent Transition** | A Transition that, requested more than once with the same `triggerId`, yields the same resulting State and fires its Action at most once | Retryable Transition. Retryable means "try again later"; idempotent means "safe to try again now" |
| **Version** | A monotonically increasing counter on the Context row, used to detect concurrent modification via optimistic locking | The Transition Log's `sequence_no`, which counts applied Transitions rather than writes |

Two distinctions in that table are worth restating because everything downstream depends on them. **Guard versus Action** is the difference between deciding and doing: a condition that appears in an Action is a Guard evaluated too late, and it means the machine already moved forward on a Transition it should have refused. **Idempotent versus retryable** is the difference between two independent properties: `INSUFFICIENT_BALANCE` is retryable but the Transition is not idempotent (a second coin genuinely changes things), while `completeTrip` on an already-`COMPLETED` Trip is idempotent but not retryable (retrying will never produce a different outcome).

### The causal chain

```mermaid
flowchart TD
    S[State] --> T[Transition]
    T --> G[Guard]
    G --> TR[Trigger / Event]
    TR --> A[Action / Side Effect]
    A --> IT[Invalid Transition Handling]
    IT --> PR[Persistence and Recovery]
```

Read as one sentence: a Context occupies exactly one State, moves via a Transition, permitted only if its Guard holds, evaluated in response to a Trigger, firing an Action on success and an explicit typed rejection on failure, with the current State and its history persisted so the system recovers correctly after a crash or a distributed handoff.

Every chapter of Parts II through VII elaborates one link. Nothing in this book is outside the chain.

### The ten-question decision framework

Applied in order, these ten questions produce a design. Each question names its output artifact and the defect that follows from skipping it.

```mermaid
flowchart TD
    Q1["1. What is the finite set of States?"] --> Q2["2. What Triggers a Transition —<br/>command, event, or timer?"]
    Q2 --> Q3["3. What Guard must hold?"]
    Q3 --> Q4["4. What Actions fire on entry,<br/>exit, or during?"]
    Q4 --> Q5["5. Can each Transition be<br/>retried safely?"]
    Q5 --> Q6["6. What happens on an<br/>Invalid Transition?"]
    Q6 --> Q7["7. Flat enum, or hierarchy?"]
    Q7 --> Q8["8. Who owns the authoritative State?"]
    Q8 --> Q9["9. Snapshot, Transition Log, or both?"]
    Q9 --> Q10["10. How does it recover from a<br/>crash mid-Transition?"]
```

**1. What is the finite set of States, and is it truly finite?**
Output: the State list, with each marked terminal or not, and terminal ones marked with a kind. Two checks: every State reachable from the initial State, and some Terminal State reachable from every State. *Skipping it* yields States discovered incrementally as boolean flags, and the real state space becomes a product nobody has enumerated.

**2. What Triggers a Transition — a command, an external event, or a timer?**
Output: the Trigger list with its source per Trigger. This decides API shape for commands, consumer and dead-letter design for events, and scheduler and clock strategy for timers. *Skipping it* yields non-terminal States with no escape edge, because timer-driven Triggers are the ones forgotten.

**3. What Guard conditions must hold before each Transition is allowed?**
Output: named Guard clauses per Transition, each marked retryable or not, and each traced to the invariant it preserves. *Skipping it* yields conditions scattered across controllers and services, drifting apart, with one copy missing the cancellation check.

**4. What Actions fire on entry, on exit, or during the Transition?**
Output: the Action column of the transition table, each Action classified internal or externally visible. *Skipping it* yields a State diagram that is topologically correct and commercially wrong — the classic being a cancel path that charges a fee but forgets to release the reserved resource.

**5. Can each Transition be retried safely — is it idempotent?**
Output: an idempotency key per Transition, derived from `(contextId, transitionName, triggerId)`, and a decision per (State, Trigger) cell to reject or absorb. *Skipping it* yields double charges and double dispenses on the first message redelivery.

**6. What happens when an Invalid Transition is attempted?**
Output: a fully populated (State × Trigger) matrix, an exception hierarchy, and an HTTP status mapping — 409 for retryable, 422 for permanently impossible, dead-letter for event-driven. *Skipping it* yields silent no-ops returning 200 to callers whose request did nothing.

**7. Is State a single flat enum, or does it have hierarchy or composition?**
Output: a flat State list or a nested one, plus the persisted representation (a dotted path or a `substatus` column) and explicit history semantics for each composite. *Skipping it* yields a global abort edge duplicated across N States, with one forgotten.

**8. Who owns the authoritative copy of the State in a distributed deployment?**
Output: a named single writer per Context, and a rule for every reader — read from the owner, or accept staleness explicitly. *Skipping it* yields two services writing the same `status` column with no coordination, which optimistic locking detects and nothing resolves.

**9. How is State persisted — as a current snapshot, as a Transition Log, or both?**
Output: schema. The default answer is both: a `status` column for the current position and an append-only `transition_log` for history. *Skipping it* yields a system that cannot answer "how did this row get here" and, because history was never captured, never will.

**10. How does the system recover if it crashes mid-Transition?**
Output: the transaction boundary (State change and log row together), the outbox for external effects, and a reconciliation job for Contexts stuck in intermediate States. *Skipping it* yields Contexts permanently parked in `DISPENSING` with the money taken and nothing dispensed.

### Question-to-defect mapping

| Unanswered question | Production symptom |
|---|---|
| 1 — State set | Impossible combinations in the database; nobody can enumerate the statuses |
| 2 — Trigger sources | Contexts stuck forever in a State that awaited a command that never came |
| 3 — Guards | Same rule implemented four ways; one copy missing a condition |
| 4 — Actions | Resource leaks on the cancel path; fees charged without the matching release |
| 5 — Idempotency | Duplicate charges, duplicate dispenses, duplicate emails |
| 6 — Invalid Transitions | HTTP 200 for requests that did nothing; missing revenue found weeks later |
| 7 — Hierarchy | An abort path that works from three States and silently fails from the fourth |
| 8 — Ownership | Lost updates; two services overwriting each other's Status |
| 9 — Persistence | "How did this get to CANCELLED?" is unanswerable, permanently |
| 10 — Recovery | Contexts parked in intermediate States after every deployment |

### The framework applied: Trip lifecycle

Working the ten questions end to end on one system shows the output shape.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestRide [noActiveTripForRider]
    Requested --> DriverAssigned : assignDriver [driverAvailable and acceptedWithinSla]
    Requested --> Cancelled : matchingTimeout [elapsed >= 120s]
    Requested --> Cancelled : cancel [requesterIsRider]
    DriverAssigned --> InProgress : startTrip [driverWithin100mOfPickup]
    DriverAssigned --> Requested : driverCancelled [reassignAttempts < 3]
    DriverAssigned --> Cancelled : driverCancelled [reassignAttempts >= 3]
    DriverAssigned --> Cancelled : cancel [requesterIsRider]
    InProgress --> Completed : completeTrip [vehicleWithin200mOfDropoff]
    InProgress --> Cancelled : cancel [requesterIsSupport and safetyIncidentLogged]
    Completed --> [*]
    Cancelled --> [*]
```

| # | Question | Answer for `Trip` |
|---|---|---|
| 1 | State set | 5 States; `COMPLETED` terminal/success, `CANCELLED` terminal/cancelled. All reachable; all reach a terminal |
| 2 | Trigger sources | `requestRide`, `cancel`, `completeTrip` are commands; `assignDriver`, `driverCancelled` are events from matching; `matchingTimeout` is a timer |
| 3 | Guards | `noActiveTripForRider`, `driverAvailable`, `acceptedWithinSla`, `driverWithin100mOfPickup`, `vehicleWithin200mOfDropoff`, `reassignAttempts < 3`, `requesterIsRider`, `requesterIsSupport` |
| 4 | Actions | Entry to `REQUESTED`: publish + start 120s timer. Exit: cancel timer. Entry to `IN_PROGRESS`: start metering. `trip.complete`: compute fare (internal), charge rider + receipt + publish (external) |
| 5 | Idempotency | Key = `tripId + transitionName + triggerId`, unique-indexed on `transition_log`. `completeTrip` on `COMPLETED` absorbs; `assignDriver` on `DRIVER_ASSIGNED` rejects unless the same `triggerId` |
| 6 | Invalid Transitions | Matrix fully populated ([Chapter 5](../05-transition-models/README.md)). Commands → 409 retryable / 422 terminal; events → DLQ with source Status recorded; timers → absorbed silently |
| 7 | Hierarchy | Flat. Only two States share an exit Action, below the three-State threshold |
| 8 | Ownership | Trip service is sole writer of `trips.status`. Matching service emits events; it never writes the column |
| 9 | Persistence | Both: `trips.status` snapshot plus `transition_log` append-only |
| 10 | Recovery | State change + log row in one transaction; external effects via outbox; a reconciliation job cancels Trips in `REQUESTED` beyond 10 minutes whose timer was lost |

Answer 10's reconciliation job is the honest admission that timers get lost — a scheduler node dies holding the only reference to a 120-second timeout. The State machine's correctness cannot rest on a timer firing; it rests on a periodic sweep that recomputes what *should* have fired, which is why question 2's answer must record not just "a timer" but "which sweep recovers it."

### The contrast case, for calibration

The same ten questions applied to `Product.visibility` in a catalog where archiving is a reversible display toggle: question 1 gives three values with free reachability, question 3 gives no Guards, question 4 gives no Actions, and questions 5 through 10 are all "not applicable." Six of ten questions have no content, which is the signal from [Chapter 8](../08-domain-boundaries/README.md) that this is a level-0 label and needs an enum column and nothing else. The framework identifies non-state-machines as reliably as it designs state machines.

## Model / Design

The Part I model in one diagram, with every element defined above:

```mermaid
classDiagram
    class Context {
        +UUID id
        +State currentState
        +long version
        +apply(Trigger) TransitionResult
    }
    class State {
        <<interface>>
        +String name()
        +TerminalKind terminalKind()
    }
    class TransitionDefinition {
        +String name
        +State source
        +Class triggerType
        +State target
    }
    class Trigger {
        <<interface>>
        +UUID triggerId
        +Instant firedAt
    }
    class Guard {
        <<interface>>
        +evaluate(Context, Trigger) GuardResult
    }
    class Action {
        <<interface>>
        +execute(Context, Trigger)
        +isExternal() boolean
    }
    class TransitionLogEntry {
        +long sequenceNo
        +String transitionName
        +String fromStatus
        +String toStatus
        +UUID triggerId
        +Instant occurredAt
    }
    Context --> State : holds exactly one
    TransitionDefinition --> State : source and target
    TransitionDefinition --> Guard : permits
    TransitionDefinition --> Action : consequence
    Trigger --> TransitionDefinition : selects
    Context --> TransitionLogEntry : accumulates
```

Part II takes each of these seven classes and develops it into a full entity with fields, relationships, common mistakes, and alternative models.

## Database

The Part I schema, consolidated — a Context table and a shared Transition Log serve any number of Context types.

```sql
-- One table per Context type. The status column is the persisted State projection.
CREATE TABLE trips (
    id             UUID        PRIMARY KEY,
    rider_id       UUID        NOT NULL,
    status         VARCHAR(32) NOT NULL,
    state_data     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    terminal_kind  VARCHAR(16),
    version        BIGINT      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    terminated_at  TIMESTAMPTZ,
    CONSTRAINT trips_status_valid CHECK (
        status IN ('REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS','COMPLETED','CANCELLED')
    ),
    CONSTRAINT trips_terminal_consistent CHECK (
        (terminal_kind IS NULL) = (terminated_at IS NULL)
    )
);

CREATE INDEX idx_trips_live ON trips (status, created_at) WHERE terminal_kind IS NULL;

-- One shared log for every Context type in the service.
CREATE TABLE transition_log (
    id              BIGSERIAL   PRIMARY KEY,
    context_type    VARCHAR(64) NOT NULL,
    context_id      UUID        NOT NULL,
    sequence_no     BIGINT      NOT NULL,
    transition_name VARCHAR(96) NOT NULL,
    from_status     VARCHAR(32),
    to_status       VARCHAR(32) NOT NULL,
    trigger_type    VARCHAR(96) NOT NULL,
    trigger_id      UUID,
    trigger_payload JSONB       NOT NULL DEFAULT '{}'::jsonb,
    actor           VARCHAR(96),
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (context_type, context_id, sequence_no)
);

CREATE UNIQUE INDEX idx_transition_log_trigger
    ON transition_log (context_type, context_id, trigger_id) WHERE trigger_id IS NOT NULL;
```

Three queries answer the operational questions this design exists to make answerable:

```sql
-- "How did this Trip get to its current Status?"
SELECT sequence_no, transition_name, from_status, to_status, actor, occurred_at
FROM transition_log
WHERE context_type = 'Trip' AND context_id = $1
ORDER BY sequence_no;

-- "Which Contexts are stuck?" — the question 10 reconciliation sweep.
SELECT id, status, created_at
FROM trips
WHERE terminal_kind IS NULL
  AND status = 'REQUESTED'
  AND created_at < now() - INTERVAL '10 minutes';

-- "Which Transition is our commercial cancellation cost?" — needs named Transitions.
SELECT transition_name, count(*) 
FROM transition_log
WHERE context_type = 'Trip' AND to_status = 'CANCELLED'
  AND occurred_at >= now() - INTERVAL '7 days'
GROUP BY transition_name
ORDER BY 2 DESC;
```

The third query is only possible because [Chapter 5](../05-transition-models/README.md) insisted on business-named Transitions rather than deriving labels from source and target — `trip.cancel-after-assignment` (fee charged) and `trip.abandon-after-reassign-limit` (no fee) both read `DRIVER_ASSIGNED → CANCELLED` and must not be counted together.

## Tradeoffs

The positions Part I has taken, in one table.

| Question | Position | Because |
|---|---|---|
| Legality checks | Explicit Transition definitions, not `if/else` ladders | The ladder discards source State, Trigger, and history |
| Boolean flags beside `status` | Forbidden if they appear in any Guard | Such flags are undiscovered States that multiply the space invisibly |
| State representation | Enum for uniform data; sealed interface of records when States carry different Guard-relevant fields | Sealed variants make impossible states unrepresentable |
| Persisting a rich State | `status` discriminator + `state_data JSONB` + `CHECK` constraints | Keeps the column indexable while variant fields stay flexible |
| Guard failure | Typed rejection naming the Guard, current Status, and a retryable flag | A bare boolean or silent return loses everything the caller needs |
| Same Trigger, several targets | Several Transitions with disjoint Guards | Branching inside an Action hides topology from the diagram and the table |
| Time and remote data in Guards | Passed in on the Trigger payload | Guards must be pure to be testable and replayable |
| External side effects | Outbox row inside the transaction, dispatch after commit | A State change must not depend on third-party availability |
| Action failure | The Transition stands; the effect retries | It already committed; failing the caller misinforms them |
| Two irreversible effects in one Transition | Split with an intermediate State | The intermediate State makes partial completion recoverable |
| Terminality | A `terminal_kind` enum, not an `is_closed` boolean | Billing, compensation, and metrics all branch on the kind |
| History | Append-only Transition Log from day one | History not captured cannot be reconstructed later |
| Apparatus level | Chosen per entity, from validated enum to full outbox | Uniform application in either direction is a design failure |

## Interview Angle

- Opening with questions 1, 2, 3, and 4 out loud, before drawing anything, is the single highest-leverage move available. It signals derivation rather than recall and controls the direction of the next forty minutes.
- Questions 5, 6, and 10 are where senior candidates separate. Idempotency, Invalid Transition handling, and crash recovery are the follow-ups interviewers hold in reserve; volunteering them changes the register of the conversation.
- Question 8 — who owns the authoritative State — is asked in nearly every distributed variant and is the one most often unprepared for. The answer is always a single named writer per Context, with readers explicitly accepting staleness.
- The Guard/Action distinction is probed by suggesting a condition inside an Action ("if the charge fails, set it back"). Naming it as a Guard evaluated too late is the pass.
- Being able to say "this is not a state machine, it is a labeled enum" about part of the problem is a scoping signal. Over-applying the apparatus is a real negative, not a safe default.
- Keeping the vocabulary precise under pressure — Trigger requests, Transition happens, Guard permits, Action follows — is itself the signal. Interviewers hear the imprecision before they hear the design.

## Key Takeaways

- The vocabulary is closed: Context, State, Status, Transition, Trigger, Guard, Action, side effect, Invalid Transition, Terminal State, Composite State, Transition Log, Idempotent Transition, Version. Every later part uses these exactly.
- The causal chain — State → Transition → Guard → Trigger → Action → Invalid Transition Handling → Persistence and Recovery — is the whole book's structure; nothing lies outside it.
- Ten questions produce a complete design, and each unanswered question maps to a specific, predictable production defect.
- Questions 1 through 4 produce the transition table; 5, 6, and 10 produce the correctness properties; 7, 8, and 9 produce the architecture and the schema.
- The framework also identifies non-state-machines: when six of the ten questions have no content, the entity is a label and needs an enum column.
- Guards decide, Actions do, and a condition found inside an Action is a Guard that ran too late.
- Next: [Part II — Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) turns this vocabulary into a concrete domain model.
