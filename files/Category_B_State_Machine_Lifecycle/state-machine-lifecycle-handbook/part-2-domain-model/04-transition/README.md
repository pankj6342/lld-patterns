# Transition

> The named, legal move from one State to another — and the decision that shapes every state-machine codebase: is a Transition data or behaviour?

**Depends on:** [State](../03-state/README.md), [Context](../02-context/README.md), [Part I — Transition Models](../../part-1-foundations/05-transition-models/README.md)
**Used by:** [Guard](../05-guard/README.md), [Trigger and Event](../06-trigger-and-event/README.md), [Action](../07-action/README.md), [Transition Log and History](../09-transition-log-and-history/README.md)

## Core Idea

A Transition is a five-tuple: *from* State, *to* State, the Trigger that requests it, the Guard that permits it, and the Actions it fires. Enumerating that set completely is what makes a state machine a specification rather than an accumulation of methods — the legal moves become a finite table that can be reviewed, diffed, tested exhaustively, and printed on a wall. Everything not in the table is an [Invalid Transition](../../part-1-foundations/05-transition-models/README.md), by construction rather than by omission.

## Concept

### The completeness property

The value of modelling Transitions explicitly is not that each individual move becomes clearer; it is that the *absence* of a move becomes visible. With *S* States and *T* Trigger types there are *S × T* cells in the matrix. A machine with 5 States and 6 Triggers has 30 cells, of which perhaps 9 are legal. The other 21 are Invalid Transitions, and their being Invalid is a deliberate, reviewable decision rather than an accident of which methods someone happened to write.

This matters most for the questions that are hard to answer in procedural code: *can a Trip be cancelled after completion?* *Can money be inserted while dispensing?* *Can a card be ejected mid-PIN-entry?* In a Transition table, these are lookups. In an `if`-ladder codebase, they are archaeology.

```mermaid
flowchart LR
    M["S States x T Triggers<br/>= S*T matrix cells"]
    M --> LEG["Legal cells:<br/>declared Transitions"]
    M --> ILL["Remaining cells:<br/>Invalid Transitions"]
    ILL --> WHY["Being invalid is a decision,<br/>not an omission"]
```

### Transition as data versus Transition as behaviour

This is the fork in the road, and the choice propagates into persistence, testing, and how the machine is changed in production.

**As data**, a Transition is a row or a record in a table: `(REQUESTED, ASSIGN_DRIVER, DRIVER_ASSIGNED, DriverAvailableGuard, [NotifyRiderAction])`. The engine looks up `(currentStatus, triggerType)`, finds zero or one match, evaluates the Guard, applies the move. The machine can be printed, visualised, and diffed. Adding a Transition is adding a row to a list.

**As behaviour**, a Transition is a method on a State object: `HasMoneyState.selectProduct(machine, productId)` decides internally which State to move to. Behaviour and rule are co-located, which reads naturally and handles complex conditional targets ("go to `Dispensing` if change is available, else `Refunding`") without a special mechanism.

| | Transition as data | Transition as behaviour |
|---|---|---|
| Machine is enumerable at runtime | Yes — iterate the table | No — must read the code |
| Auto-generated diagram | Yes | No |
| Conditional target State | Needs multiple rows with mutually exclusive Guards | Natural — an `if` inside the method |
| Adding a State | Add rows | Add a class, edit others that transition into it |
| Reconfigurable without deploy | Possible (table-driven) | No |
| Complex Action sequences | Awkward in a row | Natural |
| Testability | Table-driven tests over all cells | Per-class unit tests |
| Typical fit | Business lifecycles, workflow engines | Device controllers, rich per-State behaviour |

The position this book takes: **declare Transitions as data, implement Guards and Actions as behaviour.** The table gives the completeness property and the free diagram; the Guard and Action objects give the expressive power. What the table must never contain is *logic* — a `condition_sql` column or an expression string is a small interpreter that will grow into a bad programming language. The table holds a Guard's *name*; the Guard is code.

Conditional targets are handled without special machinery: two rows from the same `(from, trigger)` with mutually exclusive Guards, evaluated in declared priority order. The requirement that exactly zero or one Guard passes is a property worth testing, and it is testable precisely because the Transitions are data.

```mermaid
stateDiagram-v2
    [*] --> Authenticated : pinValidated [attemptsRemaining]
    Authenticated --> Dispensing : withdraw [sufficientBalance && cashAvailable]
    Authenticated --> Authenticated : withdraw [insufficientBalance]
    Authenticated --> ReducedService : withdraw [balanceOk && !cashAvailable]
    Dispensing --> Idle : dispenseComplete
    Dispensing --> Reversal : dispenseFailed
    Reversal --> Idle : reversalPosted
    ReducedService --> Idle : ejectCard
    Authenticated --> Idle : ejectCard
```

Three rows share `(Authenticated, withdraw)` with mutually exclusive Guards, and each lands somewhere different. Two of those rows exist only because the ATM seed problem distinguishes "the account lacks funds" from "the machine lacks cash" — a distinction that would be invisible if `withdraw` were a single method returning an error code, and that is explicit here because the target States differ.

### Self-transitions

`HasMoney --> HasMoney : insertMoney` is a real Transition, not a no-op. It has a Guard (the note is valid, the balance would not exceed a maximum), an Action (update the displayed balance), and it appends a Transition Log entry. Its distinguishing property is whether it re-runs the State's exit and entry Actions — an *internal* Transition does not, an *external* self-transition does. For a vending machine, inserting a second coin must not re-run `Idle`'s entry Action that resets the balance to zero, so it is internal. This distinction is UML's, and it becomes essential in [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md) where re-entering a parent State re-enters children.

### Transitions that fan in

Some Triggers are legal from many States: `cancel` on a Trip, `ejectCard` on an ATM, `powerFailure` on any device. Writing these as one row per source State is verbose and, worse, easy to leave incomplete when a State is added. Two mitigations: declare the Transition against a set of source States (`from: any non-terminal`), or hang it on a Composite State that contains all the sources. The second is cleaner because it makes the grouping explicit in the machine rather than in a wildcard, and it is one of the two main justifications for hierarchy.

Wildcards deserve suspicion. `from: *` means "including States that do not exist yet," which is a promise nobody can keep — a future `SETTLING` State would silently accept `cancel` with no one having decided that it should. `from: any non-terminal` is meaningfully narrower and expresses a real invariant ([Terminal State](../08-terminal-state/README.md) explains why terminality is the natural boundary here).

### What a Transition is not

It is not a row per Context instance. "Trip 42 moved from REQUESTED to DRIVER_ASSIGNED at 10:03" is a [Transition Log entry](../09-transition-log-and-history/README.md). The Transition is the rule that permitted it. [Chapter 1](../01-entities-aggregates-relationships/README.md) makes this point structurally; it is repeated here because the naming collision causes real schema damage.

It is also not the Trigger. `assignDriver` is a Trigger; `REQUESTED --assignDriver--> DRIVER_ASSIGNED` is a Transition. The same Trigger name may appear in several Transitions from different States with different targets, which is exactly why they must be separate concepts.

## Model / Design

### Fields

| Field | Type | Required | Notes |
|---|---|---|---|
| `fromStatus` | State | Yes | The origin; may be a Composite State, covering all children |
| `toStatus` | State | Yes | The destination; equal to `fromStatus` for a self-transition |
| `trigger` | TriggerType | Yes | Together with `fromStatus`, the lookup key |
| `guard` | Guard reference | No | Absent means unconditionally permitted from this State |
| `actions` | ordered list of Action refs | No | Transition Actions; State entry/exit Actions are separate |
| `priority` | int | No | Disambiguates multiple rows sharing `(from, trigger)` |
| `kind` | INTERNAL / EXTERNAL | No | For self-transitions and composite re-entry; default EXTERNAL |
| `idempotencyMode` | enum | No | Whether a repeat Trigger is a no-op or an error ([Part IV](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md)) |
| `description` | String | No | Rendered into generated documentation and diagrams |

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [State](../03-state/README.md) | 2 per Transition (from, to) | References; a State's outgoing set is derived |
| [Trigger](../06-trigger-and-event/README.md) | 1 | Lookup key component |
| [Guard](../05-guard/README.md) | 0..1 (composable into many) | Precondition |
| [Action](../07-action/README.md) | 0..* ordered | Consequence |
| [Transition Log entry](../09-transition-log-and-history/README.md) | 1 definition → 0..* records | Each taken Transition appends one entry |
| [Context](../02-context/README.md) | applied to | Not owned by |

### The transition table as the primary artifact

For the Trip machine, the complete table — nine rows, and the fact that it is exactly nine is the point:

| # | From | Trigger | To | Guard | Actions |
|---|---|---|---|---|---|
| 1 | — (initial) | `requestTrip` | REQUESTED | `riderInGoodStanding` | `searchForDrivers` |
| 2 | REQUESTED | `assignDriver` | DRIVER_ASSIGNED | `driverAvailable && driverNearby` | `notifyRider`, `notifyDriver`, `startArrivalTimer` |
| 3 | REQUESTED | `cancel` | CANCELLED | — | `stopDriverSearch` |
| 4 | REQUESTED | `searchTimeout` | CANCELLED | `noDriverFound` | `notifyRiderNoDrivers` |
| 5 | DRIVER_ASSIGNED | `startTrip` | IN_PROGRESS | `driverAtPickup` | `beginTracking`, `cancelArrivalTimer` |
| 6 | DRIVER_ASSIGNED | `driverCancels` | REQUESTED | `reassignmentAllowed` | `releaseDriver`, `restartSearch` |
| 7 | DRIVER_ASSIGNED | `cancel` | CANCELLED | — | `releaseDriver`, `maybeChargeCancellationFee` |
| 8 | IN_PROGRESS | `completeTrip` | COMPLETED | `atDropoff` | `calculateFare`, `capturePayment`, `releaseDriver` |
| 9 | IN_PROGRESS | `cancel` | CANCELLED | `operatorOverride` | `releaseDriver`, `partialFare` |

Two rows are worth pausing on. Row 4 is a timer Transition — the Trigger is a clock, not a person, and without it Trips with no available driver sit in `REQUESTED` forever ([Chapter 10](../10-timeout-and-timer-driven-transitions/README.md)). Row 6 moves *backward*, which is legal and common; lifecycles are not required to be acyclic, and a design that assumes forward-only progress will be unable to express driver reassignment.

Also note what is absent: no row has `COMPLETED` as its origin. That is the whole content of `COMPLETED` being Terminal, and it is verified by scanning one column.

### Alternative models

**Switch-based dispatch.** A single `switch (status)` inside each Trigger handler. Fine for three States; loses the completeness property immediately after.

**Guard-first (rules-engine) dispatch.** Evaluate all Guards against the current Context and take whichever Transition matches, without keying on a Trigger. Powerful for machines driven by continuously changing conditions (an adaptive traffic controller reacting to sensor loads), and much harder to reason about because the ordering of evaluation becomes the specification. Reserve for genuinely condition-driven machines.

**Petri nets / parallel regions.** When a Context must occupy several States at once, a flat Transition table cannot express it. Almost always this is a sign that one Context should be several; occasionally (a machine with an independent door State and brew State) it is real, and [Chapter 11](../11-composite-and-hierarchical-state/README.md) handles it with orthogonal regions.

## Code

Declaring Transitions as data, with Guards and Actions as behaviour:

```java
package com.handbook.statemachine.domain.trip;

public record TransitionDefinition<S extends Enum<S>, T extends Enum<T>>(
        S from,
        T trigger,
        S to,
        Guard<S, T> guard,          // Guard.ALWAYS when unconditional
        List<Action<S, T>> actions,
        int priority,
        TransitionKind kind
) {
    public static <S extends Enum<S>, T extends Enum<T>>
    TransitionDefinition<S, T> of(S from, T trigger, S to, Guard<S, T> guard, Action<S, T>... actions) {
        return new TransitionDefinition<>(from, trigger, to, guard, List.of(actions),
                                          0, TransitionKind.EXTERNAL);
    }
}

public enum TransitionKind { EXTERNAL, INTERNAL }
```

The machine definition, built once as a Spring bean:

```java
@Component
public class TripStateMachine implements StateMachineDefinition<TripStatus, TripTrigger> {

    private final Map<Key<TripStatus, TripTrigger>, List<TransitionDefinition<TripStatus, TripTrigger>>> table;

    public TripStateMachine(TripGuards g, TripActions a) {
        this.table = index(List.of(
            of(REQUESTED,       ASSIGN_DRIVER,  DRIVER_ASSIGNED,
               g.driverAvailable().and(g.driverNearby()),
               a.notifyRider(), a.notifyDriver(), a.startArrivalTimer()),

            of(REQUESTED,       CANCEL,         CANCELLED,
               Guard.always(), a.stopDriverSearch()),

            of(REQUESTED,       SEARCH_TIMEOUT, CANCELLED,
               g.noDriverFound(), a.notifyRiderNoDrivers()),

            of(DRIVER_ASSIGNED, START_TRIP,     IN_PROGRESS,
               g.driverAtPickup(), a.beginTracking(), a.cancelArrivalTimer()),

            of(DRIVER_ASSIGNED, DRIVER_CANCELS, REQUESTED,
               g.reassignmentAllowed(), a.releaseDriver(), a.restartSearch()),

            of(DRIVER_ASSIGNED, CANCEL,         CANCELLED,
               Guard.always(), a.releaseDriver(), a.maybeChargeCancellationFee()),

            of(IN_PROGRESS,     COMPLETE_TRIP,  COMPLETED,
               g.atDropoff(), a.calculateFare(), a.capturePayment(), a.releaseDriver()),

            of(IN_PROGRESS,     CANCEL,         CANCELLED,
               g.operatorOverride(), a.releaseDriver(), a.partialFare())
        ));
    }

    @Override
    public Optional<TransitionDefinition<TripStatus, TripTrigger>> find(TripStatus from, TripTrigger trigger) {
        return table.getOrDefault(new Key<>(from, trigger), List.of()).stream().findFirst();
    }

    @Override
    public Set<TripTrigger> permittedTriggers(TripStatus from) {
        return table.keySet().stream()
                .filter(k -> k.from() == from)
                .map(Key::trigger)
                .collect(toUnmodifiableSet());
    }

    @Override
    public boolean isTerminal(TripStatus s) { return s.isTerminal(); }
}
```

`find` returning `Optional` is the whole Invalid Transition mechanism: an empty result is a rejection, never a silent skip. Where several rows share a key, `find` must evaluate Guards in priority order — shown simplified here, developed in [Guard](../05-guard/README.md).

Because the table is data, structural properties are testable without exercising any business logic:

```java
@Test
void everyNonTerminalStateHasAtLeastOneOutgoingTransition() {
    for (TripStatus s : TripStatus.values()) {
        if (!s.isTerminal()) {
            assertThat(machine.permittedTriggers(s)).isNotEmpty();   // no dead ends
        }
    }
}

@Test
void terminalStatesHaveNoOutgoingTransitions() {
    for (TripStatus s : TripStatus.values()) {
        if (s.isTerminal()) {
            assertThat(machine.permittedTriggers(s)).isEmpty();
        }
    }
}

@Test
void everyStateIsReachableFromTheInitialState() {
    assertThat(reachableFrom(TripStatus.REQUESTED))
        .containsExactlyInAnyOrder(TripStatus.values());          // no unreachable States
}
```

These three tests catch the majority of machine-definition bugs — dead ends, leaky Terminal States, and unreachable States — and none of them is expressible when Transitions are scattered across `if` statements.

## Database

Transitions belong in code. When they must be data — a workflow product where administrators configure the machine — the schema is this, and the Guard column holds a *name*, never an expression:

```sql
CREATE TABLE transition_definitions (
    id             UUID PRIMARY KEY,
    machine_type   VARCHAR(48) NOT NULL,
    from_status    VARCHAR(32) NOT NULL,
    trigger        VARCHAR(48) NOT NULL,
    to_status      VARCHAR(32) NOT NULL,
    guard_name     VARCHAR(64),            -- resolved to a registered Guard bean; NOT an expression
    action_names   VARCHAR(64)[] NOT NULL DEFAULT '{}',
    priority       SMALLINT    NOT NULL DEFAULT 0,
    kind           VARCHAR(8)  NOT NULL DEFAULT 'EXTERNAL',
    description    TEXT,
    effective_from TIMESTAMPTZ NOT NULL DEFAULT now(),
    effective_to   TIMESTAMPTZ,
    CONSTRAINT td_kind_valid CHECK (kind IN ('EXTERNAL','INTERNAL')),
    CONSTRAINT td_self_transition_kind CHECK (from_status <> to_status OR kind IS NOT NULL)
);

-- The runtime lookup: one index, covering.
CREATE UNIQUE INDEX idx_td_lookup
    ON transition_definitions (machine_type, from_status, trigger, priority)
 WHERE effective_to IS NULL;
```

Two design notes. `guard_name` referencing a deployed bean keeps logic in code while allowing the *wiring* to be configured; a `condition_expression TEXT` column instead would be a homemade language with no type checking, no tests, and no debugger. And `effective_from`/`effective_to` rather than `UPDATE`-in-place means machine definitions are versioned: a Context that transitioned last month can be explained by the rules that were live last month, which is the difference between an auditable workflow engine and one that cannot reconstruct its own past decisions.

Verifying the machine's structure in SQL, which is available for free once Transitions are rows:

```sql
-- States with no outgoing Transition that are not declared Terminal: dead ends.
SELECT sd.status
  FROM state_definitions sd
  LEFT JOIN transition_definitions td
         ON td.machine_type = sd.machine_type
        AND td.from_status = sd.status
        AND td.effective_to IS NULL
 WHERE sd.machine_type = 'TRIP'
   AND sd.is_terminal = false
 GROUP BY sd.status
HAVING count(td.id) = 0;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Transition representation | Data (table/list) | Behaviour (State methods) | Data for the declaration, behaviour for Guards and Actions |
| Where Transitions live | Code | Database rows | Code unless non-engineers must edit the machine at runtime |
| Guard in a data-driven table | `guard_name` → bean | `condition_expression` string | Name. An expression column becomes an untested interpreter |
| Conditional targets | Multiple rows + exclusive Guards | One row + branching Action | Multiple rows — keeps target States visible in the table and the diagram |
| Fan-in Triggers (`cancel`) | One row per source State | Composite State parent | Composite parent; explicit grouping beats a wildcard |
| Wildcard source | `from: *` | `from: any non-terminal` | Non-terminal. `*` silently includes States not yet invented |
| Self-transitions | Internal (no entry/exit) | External (re-run entry/exit) | Internal by default; external only when re-entry semantics are intended |
| Definition history | Mutate rows in place | `effective_from`/`effective_to` | Versioned rows, so past decisions remain explicable |

## Interview Angle

- Asking for the transition table, explicitly, is the fastest way to see whether a candidate can specify a machine. Strong candidates produce a table with a Guard column; weak ones produce a list of method names.
- The follow-up that separates levels: "which cells of the S×T matrix are invalid, and what happens when one is attempted?" The answer must be a typed rejection, not a silent no-op.
- Backward Transitions (driver cancels, Trip returns to REQUESTED) are worth raising deliberately. Candidates who assumed a linear pipeline usually have to redesign on the spot.
- "Two Transitions from the same State on the same Trigger" tests whether the candidate has a disambiguation mechanism — mutually exclusive Guards plus priority — or will hand-wave.
- A candidate who volunteers that the table enables generated diagrams and structural tests is thinking about the machine as an artifact, which is the level this chapter is aiming at.

## Key Takeaways

- A Transition is (from, trigger, to, guard, actions). Enumerating the set completely is what makes the machine a specification.
- The matrix view matters because it makes *invalid* moves explicit decisions rather than accidental omissions.
- Declare Transitions as data; implement Guards and Actions as behaviour. Never put logic in the table.
- Conditional targets are several rows sharing `(from, trigger)` with mutually exclusive Guards and a priority order.
- Self-transitions are real Transitions; default them to internal so State entry Actions are not re-run.
- Lifecycles may cycle backward. Assuming forward-only progress breaks on the first reassignment or retry requirement.
- Data-driven Transitions unlock free structural tests: no dead ends, no leaky Terminal States, no unreachable States.
- Next: [Guard](../05-guard/README.md) makes the precondition a first-class, composable, pure object.
