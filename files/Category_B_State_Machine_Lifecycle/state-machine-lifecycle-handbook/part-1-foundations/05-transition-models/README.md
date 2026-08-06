# Transition Models

> Why a Transition is an object with five parts rather than an assignment statement, and why the transition table is the most valuable artifact in a lifecycle design.

**Depends on:** [Understanding State-Machine Systems](../01-understanding-state-machine-systems/README.md), [Universal Lifecycle Pattern](../02-universal-lifecycle-pattern/README.md), [State Models](../04-state-models/README.md)
**Used by:** [Guards and Invariants](../06-guards-and-invariants/README.md), [Triggers vs Actions vs Side Effects](../07-triggers-vs-actions-vs-side-effects/README.md), [Transition](../../part-2-domain-model/04-transition/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md)

## Core Idea

A Transition has five parts: **source State, Trigger, Guard, Action, target State**. When all five are named in one place, the machine becomes an artifact that can be reviewed, tested, diffed, and validated. When the Transition is expressed instead as `entity.setStatus(NEW_VALUE)` buried in a service method, four of the five parts survive only as informal control flow and the fifth — the Transition itself — does not exist at all.

The second idea in this chapter is a distinction that is easy to miss and expensive to miss: a Transition **declaration** (an edge in the design, one of maybe twenty) is not a Transition **occurrence** (a thing that happened to one Context at one instant, of which there are millions). Declarations are a schema; occurrences are data. Conflating them is why many systems have a state machine but no history.

## Concept

### The anatomy of a Transition

```mermaid
flowchart LR
    A["Trigger arrives<br/>(command / event / timer)"] --> B{"Is an edge declared<br/>for (source, Trigger)?"}
    B -->|No| R1["Invalid Transition<br/>typed rejection"]
    B -->|Yes| C{"Guard holds?"}
    C -->|No| R2["Guarded rejection<br/>typed, with reason"]
    C -->|Yes| D["Apply target State<br/>+ increment version"]
    D --> E["Fire Action"]
    E --> F["Append occurrence<br/>to Transition Log"]
```

Read the two rejection paths carefully, because they are different failures and callers need to tell them apart. "No edge declared" means the request is meaningless in this phase — `dispense` on an `Idle` vending machine, `complete` on a `Cancelled` trip. "Guard failed" means the request is meaningful but the preconditions do not hold — `selectProduct` from `HasMoney` with insufficient balance. The first is a client-logic error or a duplicate; the second is a business condition the user can often fix. Returning one undifferentiated error for both is a common API defect, and [Guards and Invariants](../06-guards-and-invariants/README.md) develops the distinction.

The five parts, with what each contributes:

| Part | Contributes | Omitting it costs |
|---|---|---|
| **Source State** | Where the edge starts; makes the origin check explicit | The Trigger becomes legal everywhere; the diagram loses meaning |
| **Trigger** | The named stimulus that requests the move | Transitions become implicit consequences of other logic |
| **Guard** | The precondition that decides permission | Business rules scatter into call sites |
| **Action** | The consequence of success | Side effects fire from arbitrary places and can be missed on new edges |
| **Target State** | Where the edge lands | Nothing — but a target with no declared source is how illegal jumps happen |

### Declared Transition versus implicit assignment

The implicit form:

```java
trip.setStatus(TripStatus.COMPLETED);
tripRepository.save(trip);
```

This compiles from anywhere, including from a State where completion is illegal. It performs no origin check, evaluates no Guard, fires no Action, and leaves no record. Its worst property is not any single omission but that it is **unconstrained by construction**: a mutable setter for the status field means every present and future line of code in the system is a potential Transition site, and no reviewer can enumerate them.

The first structural fix is therefore not to add validation, but to remove the setter. A Context should expose Triggers, never a status mutator:

```java
public class Trip {
    private TripStatus status;
    private long version;

    // No setStatus. The only way the field changes is through a declared Transition.
    void applyTransition(TransitionDeclaration edge) {
        this.status = edge.target();
        this.version++;
    }

    public void complete(Money fare) {           // a Trigger, not a setter
        TransitionDeclaration edge = MACHINE.resolve(status, TripTrigger.COMPLETE_TRIP);
        // Guard evaluation and Action dispatch follow; see Chapters 6 and 7.
        applyTransition(edge);
    }
}
```

The package-private `applyTransition` plus an absent public setter is what makes the machine's edge set actually authoritative rather than aspirational. Any state-machine design that leaves a public status setter in place has not removed the failure mode it was written to remove.

### Declaration versus occurrence

A **declaration** is design-time: `IN_PROGRESS --(COMPLETE_TRIP)[fareComputable]--> COMPLETED`, with an Action. There are as many declarations as edges in the diagram, they change only when the design changes, and they belong in code (or in configuration, for a generic engine).

An **occurrence** is runtime: *trip `a3f…` moved from `IN_PROGRESS` to `COMPLETED` at 14:02:11 UTC, triggered by `COMPLETE_TRIP` from driver `d81…`, version 3 → 4, Action `chargeFare` produced charge `ch_9k2`*. Occurrences accumulate forever and are the raw material of history, audit, debugging, and analytics.

```mermaid
flowchart TD
    subgraph Design["Declarations (design-time, ~20 rows)"]
        D1["REQUESTED --assignDriver--> DRIVER_ASSIGNED"]
        D2["DRIVER_ASSIGNED --startTrip--> IN_PROGRESS"]
        D3["IN_PROGRESS --completeTrip--> COMPLETED"]
    end
    subgraph Runtime["Occurrences (runtime, millions of rows)"]
        O1["trip a3f: REQUESTED→DRIVER_ASSIGNED @14:01:02 v0→v1"]
        O2["trip a3f: DRIVER_ASSIGNED→IN_PROGRESS @14:01:44 v1→v2"]
        O3["trip a3f: IN_PROGRESS→COMPLETED @14:02:11 v2→v3"]
        O4["trip b70: REQUESTED→CANCELLED @14:01:09 v0→v1"]
    end
    D1 -.->|instantiated as| O1
    D2 -.->|instantiated as| O2
    D3 -.->|instantiated as| O3
```

The practical consequence: the declaration set is validated (reachability, liveness, determinism) and the occurrence set is queried (how long do trips spend in `DRIVER_ASSIGNED`? which Guard rejects most often?). Systems that only model the current status have neither — no validated schema and no history. [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md) develops the occurrence side fully.

### The transition table as a design artifact

The transition table is the single most useful thing to produce when designing a lifecycle, and it is more useful than the diagram because it forces every cell to be considered. Two forms exist.

The **full matrix** — source States as rows, Triggers as columns — is the right form during design, because empty cells are visible and each one is a question that must be answered:

|  | `assignDriver` | `startTrip` | `completeTrip` | `cancel` | `searchTimeout` |
|---|---|---|---|---|---|
| **REQUESTED** | DRIVER_ASSIGNED | — | — | CANCELLED | EXPIRED |
| **DRIVER_ASSIGNED** | — | IN_PROGRESS | — | CANCELLED | — |
| **IN_PROGRESS** | — | — | COMPLETED | CANCELLED* | — |
| **COMPLETED** | — | — | — | — | — |
| **CANCELLED** | — | — | — | — | — |
| **EXPIRED** | — | — | — | — | — |

Each dash is a decision. `IN_PROGRESS × searchTimeout` is empty because the search already succeeded — that dash is obviously correct. `DRIVER_ASSIGNED × searchTimeout` being empty is a *real design decision*: it says that once a driver is assigned, no timer will ever expire the trip, so a driver who accepts and then goes silent leaves the trip in `DRIVER_ASSIGNED` indefinitely. That is a liveness hole, and the matrix is what makes it visible. In a codebase of `if` statements it is invisible, because nothing in the code represents an absence.

The starred cell (`IN_PROGRESS × cancel`) flags a Transition that exists but is heavily Guarded — cancellation mid-trip is permitted only for emergencies and produces a partial fare. Annotating the matrix with these markers turns it into a requirements document that a product owner can actually review.

The **sparse list** — one row per declared edge, with its Guard and Action — is the right form for implementation, because it is what the code contains:

| Source | Trigger | Guard | Action | Target |
|---|---|---|---|---|
| REQUESTED | assignDriver | `driverAvailable and driverNotSuspended` | notify rider, arm arrival timer | DRIVER_ASSIGNED |
| REQUESTED | cancel | — | release search, no fee | CANCELLED |
| REQUESTED | searchTimeout | `elapsed >= 120s` | release search, record supply gap | EXPIRED |
| DRIVER_ASSIGNED | startTrip | `driverWithinPickupRadius` | start meter, notify rider | IN_PROGRESS |
| DRIVER_ASSIGNED | cancel | — | charge cancellation fee if `elapsed > 60s` | CANCELLED |
| IN_PROGRESS | completeTrip | `dropoffRecorded` | compute fare, charge rider, email receipt | COMPLETED |
| IN_PROGRESS | cancel | `actorIsSupportAgent` | compute partial fare, flag for review | CANCELLED |

Both forms should exist. The matrix is reviewed once with domain experts; the sparse list becomes the code.

### Self-transitions and internal transitions

Two distinct things that look alike on a diagram.

A **self-transition** leaves the State and re-enters it, firing exit and entry Actions. Inserting a second coin into a vending machine already in `HasMoney` is usually modelled this way if entering `HasMoney` re-arms an idle timeout — the timer must be cancelled (exit) and re-armed (entry).

An **internal transition** stays in the State, updating Context data and firing an Action without touching entry/exit Actions. A driver location ping during `IN_PROGRESS` updates the route without disturbing the meter or the arrival timer.

```mermaid
stateDiagram-v2
    HasMoney --> HasMoney : insertMoney [amount > 0]
    note right of HasMoney
        Self-transition: exit Action cancels the idle timer,
        entry Action re-arms it. Balance increases.
    end note
    InProgress --> InProgress : locationPing
    note right of InProgress
        Internal transition: appends to the route,
        no exit/entry Actions, no timer disturbance.
    end note
```

The distinction is not academic. A machine that models coin insertion as an internal transition never re-arms the idle timeout, so a customer feeding coins slowly gets timed out mid-payment. A machine that models location pings as self-transitions re-arms a timer thousands of times per trip and floods the Transition Log. Choosing wrongly in either direction produces a real, hard-to-diagnose bug.

### Conditional targets

Sometimes one Trigger from one State leads to different targets depending on data. UML models this with a choice pseudo-state; in a transition table it is several declarations sharing a source and Trigger, distinguished by mutually exclusive Guards.

```mermaid
stateDiagram-v2
    state choice <<choice>>
    Authenticated --> choice : withdraw
    choice --> Dispensing : [accountFunded and cashAvailable]
    choice --> Authenticated : [not accountFunded]
    choice --> OutOfCash : [accountFunded and not cashAvailable]
```

The requirement, from [Classification Framework](../03-classification-framework/README.md), is that the Guards partition the input space: mutually exclusive and jointly exhaustive. If they are not exhaustive, some input falls through to an undeclared outcome; if they are not exclusive, the target depends on declaration order. Writing the third branch (`accountFunded and not cashAvailable`) is what stops an ATM from silently doing nothing when it is out of notes — a real failure mode that produces a customer whose account was debited by an optimistic implementation that assumed only two outcomes.

### Transition atomicity

A Transition changes State, fires an Action, and appends an occurrence. Those three are one logical unit, and if the process dies between them the Context is left inconsistent: State advanced but receipt never sent, or receipt sent twice on retry, or State advanced with no log row so nobody can tell what happened.

Within a single database, the State change and log append go in one transaction and the problem reduces to the Action. When the Action is an external call — charging a card, dispensing cash, publishing an event — it cannot join that transaction, and the choices are to commit the State first and risk a lost Action, fire the Action first and risk a duplicated one, or use an outbox that makes the intent to act durable within the same transaction. That is the subject of [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md); what matters at the modelling stage is that treating a Transition as one atomic unit is a design requirement, not an implementation detail to be discovered later.

## Model / Design

```mermaid
classDiagram
    class TransitionDeclaration {
        +TripStatus source
        +TripTrigger trigger
        +Guard guard
        +Action action
        +TripStatus target
        +Integer priority
    }
    class StateMachineDefinition {
        +List~TransitionDeclaration~ declarations
        +resolve(source, trigger, context) TransitionDeclaration
        +validate() void
    }
    class TransitionOccurrence {
        +UUID id
        +UUID contextId
        +TripStatus fromStatus
        +TripStatus toStatus
        +TripTrigger trigger
        +String actorId
        +Instant occurredAt
        +long fromVersion
        +long toVersion
    }
    StateMachineDefinition "1" --> "*" TransitionDeclaration
    TransitionDeclaration ..> TransitionOccurrence : instantiated as
```

The `priority` field on the declaration exists only to resolve deliberate overlap; when Guards are mutually exclusive it stays null, and the validator described in [Classification Framework](../03-classification-framework/README.md) rejects overlap without it.

## Code

The declaration as a record, and the definition as a validated, immutable table:

```java
package com.handbook.statemachine.foundations;

public record TransitionDeclaration(
        TripStatus source,
        TripTrigger trigger,
        Guard<Trip> guard,          // Chapter 6
        Action<Trip> action,        // Chapter 7
        TripStatus target,
        Integer priority) {

    public static TransitionDeclaration of(TripStatus source, TripTrigger trigger,
                                           TripStatus target) {
        return new TransitionDeclaration(source, trigger, Guard.alwaysTrue(),
                                          Action.none(), target, null);
    }
}
```

```java
public final class TripMachine {

    private static final List<TransitionDeclaration> DECLARATIONS = List.of(
        new TransitionDeclaration(REQUESTED, ASSIGN_DRIVER,
                Guards.driverAvailable(), Actions.notifyRiderAndArmTimer(),
                DRIVER_ASSIGNED, null),
        TransitionDeclaration.of(REQUESTED, CANCEL, CANCELLED),
        new TransitionDeclaration(REQUESTED, SEARCH_TIMEOUT,
                Guards.elapsedAtLeast(Duration.ofSeconds(120)),
                Actions.recordSupplyGap(), EXPIRED, null),
        new TransitionDeclaration(DRIVER_ASSIGNED, START_TRIP,
                Guards.driverWithinPickupRadius(), Actions.startMeter(),
                IN_PROGRESS, null),
        new TransitionDeclaration(DRIVER_ASSIGNED, CANCEL,
                Guard.alwaysTrue(), Actions.maybeChargeCancellationFee(),
                CANCELLED, null),
        new TransitionDeclaration(IN_PROGRESS, COMPLETE_TRIP,
                Guards.dropoffRecorded(), Actions.chargeFareAndEmailReceipt(),
                COMPLETED, null)
    );

    private static final Map<EdgeKey, List<TransitionDeclaration>> INDEX =
        DECLARATIONS.stream().collect(Collectors.groupingBy(
            d -> new EdgeKey(d.source(), d.trigger())));

    /** Origin check first, Guard check second — the two rejections are distinct. */
    public static TransitionDeclaration resolve(Trip trip, TripTrigger trigger) {
        List<TransitionDeclaration> candidates =
            INDEX.getOrDefault(new EdgeKey(trip.status(), trigger), List.of());

        if (candidates.isEmpty()) {
            throw new InvalidTransitionException(trip.id(), trip.status(), trigger);
        }
        return candidates.stream()
            .sorted(Comparator.comparing(d -> d.priority() == null ? 0 : d.priority()))
            .filter(d -> d.guard().test(trip).allowed())
            .findFirst()
            .orElseThrow(() -> new GuardFailedException(
                trip.id(), trip.status(), trigger,
                candidates.getFirst().guard().test(trip).reason()));
    }
}
```

The two exception types are the point of this snippet. `InvalidTransitionException` means no edge exists — a 409 in a REST API, and frequently a duplicate delivery of an event already processed. `GuardFailedException` means an edge exists but its precondition failed — a 422, with a reason the caller can act on. A single `IllegalStateException` for both loses information that clients need.

Self-transitions versus internal transitions are expressed by a flag on the declaration, because the difference is exactly "do exit/entry Actions run":

```java
public record TransitionDeclaration(
        TripStatus source, TripTrigger trigger, Guard<Trip> guard,
        Action<Trip> action, TripStatus target, Integer priority,
        boolean internal) {          // true = skip exit/entry Actions

    boolean isSelfTransition() { return source == target && !internal; }
}
```

## Database

Occurrences are persisted; declarations normally are not, because they belong in versioned code. The minimal occurrence table — expanded in [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md):

```sql
CREATE TABLE transition_log (
    id            UUID        PRIMARY KEY,
    context_type  VARCHAR(32) NOT NULL,          -- 'TRIP', 'ORDER', 'ATM_SESSION'
    context_id    UUID        NOT NULL,
    from_status   VARCHAR(32) NOT NULL,
    to_status     VARCHAR(32) NOT NULL,
    trigger_name  VARCHAR(48) NOT NULL,
    actor_type    VARCHAR(16) NOT NULL,          -- 'RIDER','DRIVER','SYSTEM','TIMER'
    actor_id      VARCHAR(64),
    from_version  BIGINT      NOT NULL,
    to_version    BIGINT      NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    trigger_key   VARCHAR(128),                  -- idempotency key, see Part IV
    CONSTRAINT transition_log_version_advances CHECK (to_version = from_version + 1)
);

-- The chronology of one Context: the query this table exists to answer.
CREATE INDEX idx_transition_log_context
    ON transition_log (context_type, context_id, occurred_at);

-- Idempotency: the same Trigger key must not produce two occurrences.
CREATE UNIQUE INDEX uq_transition_log_trigger_key
    ON transition_log (context_type, context_id, trigger_key)
    WHERE trigger_key IS NOT NULL;
```

Two details carry weight. The `CHECK (to_version = from_version + 1)` turns a gap or a repeat in the version sequence into a database error, which means a lost update or a double-apply is detected at the write rather than inferred later from inconsistent history. The partial unique index on `trigger_key` is the cheapest available mechanism for making a Transition idempotent: a retried event with the same key violates the index and the retry can be recognized as a duplicate rather than applied twice.

The one legitimate reason to persist *declarations* is a configurable engine where non-engineers author workflows:

```sql
CREATE TABLE transition_declarations (
    id             UUID        PRIMARY KEY,
    machine_key    VARCHAR(64) NOT NULL,
    machine_version INT        NOT NULL,
    source_status  VARCHAR(32) NOT NULL,
    trigger_name   VARCHAR(48) NOT NULL,
    target_status  VARCHAR(32) NOT NULL,
    guard_expr     TEXT,
    action_ref     VARCHAR(64),
    priority       INT,
    UNIQUE (machine_key, machine_version, source_status, trigger_name, priority)
);
```

`machine_version` is mandatory here, not optional. In-flight Contexts must continue to run under the declaration set they started with; editing edges under a running Context is how a trip ends up in a State that the current table says is unreachable. The `UNIQUE` constraint including `priority` is the storage-level version of the determinism check.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Status mutation | Public setter vs. Triggers only | Triggers only; a public setter makes the edge set advisory |
| Edge representation | Scattered `if` checks vs. declared table | Declared table; absences become reviewable decisions |
| Rejection typing | One `IllegalStateException` vs. `InvalidTransitionException` + `GuardFailedException` | Two types; callers must distinguish "wrong phase" from "precondition failed" |
| Declaration storage | Code constants vs. database rows | Code, versioned with the deploy; database only for multi-tenant configurable workflows, and then always versioned |
| Repeated-Trigger modelling | Self-transition vs. internal transition | Self-transition when timers/entry Actions must re-run; internal for high-frequency data updates |
| Conditional targets | Nested `if` in an Action vs. multiple Guarded declarations | Multiple declarations with exclusive, exhaustive Guards |
| Design artifact | Diagram only vs. full matrix + sparse list | Both: matrix for review (shows absences), sparse list for implementation |
| Occurrence log | Optional feature vs. written in the same transaction | Same transaction, from day one; retrofitting history is impossible |

## Interview Angle

- Drawing the full source × Trigger matrix, including the empty cells, is a strong move: it demonstrates that illegal combinations were considered rather than unmentioned, and interviewers routinely probe exactly those cells.
- "What happens if `completeTrip` arrives twice?" is the standard follow-up and it is really asking whether the candidate distinguishes the no-edge rejection from the Guard rejection, and whether a `trigger_key` makes the second call a recognized duplicate rather than an error.
- Mentioning that the Context has no public status setter is a small detail that signals real experience — it is the difference between a design that documents legal moves and one that enforces them.
- The self-transition versus internal-transition distinction rarely comes up unprompted but lands hard when it does, because it is the kind of thing that only shows up after operating a machine with timers.
- If asked to make the machine configurable at runtime, the required answer includes `machine_version` and in-flight Contexts pinned to the version they started under. Editing live edges is the trap.

## Key Takeaways

- A Transition is five things at once: source State, Trigger, Guard, Action, target State. Naming all five in one place is what makes the machine reviewable.
- Remove the public status setter. If any code can assign the status, the declared edge set is advisory rather than authoritative.
- Declarations are design-time schema (dozens); occurrences are runtime data (millions). Both are needed, and they live in different places.
- The full source × Trigger matrix is the highest-value design artifact because the empty cells are the decisions nobody writes down otherwise — including the liveness holes.
- Two rejections, two types: no declared edge (`InvalidTransitionException`, wrong phase) and Guard failure (`GuardFailedException`, precondition unmet).
- Self-transitions re-run exit/entry Actions; internal transitions do not. Picking the wrong one produces spurious timeouts or a flooded log.
- Conditional targets are several declarations with mutually exclusive, jointly exhaustive Guards — never a nested `if` inside an Action.
- State change, Action, and log append are one logical unit; when the Action is external, that unit needs an outbox rather than a database transaction.
- Next: [Guards and Invariants](../06-guards-and-invariants/README.md) takes the third part of the Transition apart.
