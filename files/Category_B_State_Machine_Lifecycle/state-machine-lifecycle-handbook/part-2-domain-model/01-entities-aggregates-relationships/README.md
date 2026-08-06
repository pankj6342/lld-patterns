# Entities, Aggregates, Relationships

> Which of the eight nouns in a state machine are real entities with rows in a database, which are code artifacts with no identity at all, and where the consistency boundary falls between them.

**Depends on:** [Part I — Understanding State-Machine Systems](../../part-1-foundations/01-understanding-state-machine-systems/README.md), [Part I — Universal Lifecycle Pattern](../../part-1-foundations/02-universal-lifecycle-pattern/README.md), [Part I — Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md)
**Used by:** [Context](../02-context/README.md), [State](../03-state/README.md), [Transition](../04-transition/README.md), [Transition Log and History](../09-transition-log-and-history/README.md)

## Core Idea

Part I established the vocabulary — State, Transition, Guard, Trigger/Event, Action, Invalid Transition, Terminal State. Those seven words are not seven entities. Exactly two of them normally become persisted entities with identity and rows (the **Context** and the **Transition Log entry**); the rest are either *definitions* that live in code or configuration, or *momentary values* that exist only for the duration of one attempted move. Getting this split right is the difference between a schema that scales and a schema where every business rule change is a migration.

## Concept

### The one aggregate that matters

A state machine has exactly one aggregate root: the **Context**. It is the object whose lifecycle the machine describes — a `VendingMachine`, an `ATM`, a `Trip`, an `Order`, a `TrafficLight`. Everything else in the model exists to serve it:

- Its current **State** is an attribute of it (persisted as the `status` column).
- Its **Transition Log** entries are children of it, owned by it, meaningless without it.
- The **Transition** definitions, **Guards**, and **Actions** are not part of the aggregate at all. They are the *machine*, not the *machine's instance*. Ten million Trips share one set of Transition definitions.

That last point is the single most important structural insight in Part II, and it is the one most often missed. Beginners model `Transition` as a per-Context row: "Trip 42 transitioned from REQUESTED to DRIVER_ASSIGNED." That is not a Transition; that is a *Transition Log entry* — a historical record of one Transition being taken. The Transition itself is the *rule* that says "from REQUESTED, on trigger `assignDriver`, if a driver is available, go to DRIVER_ASSIGNED." The rule is shared; the record is instance-specific.

```mermaid
flowchart LR
    subgraph DEF["Machine definition — shared, one per domain"]
        T["Transition rules"]
        G["Guards"]
        A["Actions"]
        SD["State set"]
    end
    subgraph INST["Instance data — one set per Context"]
        C["Context row<br/>id, status, version"]
        L["Transition Log rows"]
    end
    DEF -->|"interpreted by the engine to decide"| INST
    C -->|"appends"| L
```

### Classifying the eight nouns

| Noun | Kind | Identity | Persisted? | Lifetime |
|---|---|---|---|---|
| **Context** | Entity, aggregate root | `id` (UUID) | Yes — one row per instance | From creation to Terminal State (then archived) |
| **State** | Value / type | Name only (`IN_PROGRESS`) | As the `status` column on the Context | Instantaneous — the Context occupies one at a time |
| **Transition** | Definition (policy) | `(fromState, trigger)` composite | Usually in code; optionally a config table | Application lifetime |
| **Guard** | Definition (pure predicate) | Name (`DriverAvailableGuard`) | No — code, or a rule reference | Evaluated per attempt, holds no state |
| **Trigger / Event** | Message / command | Optional `triggerId` for idempotency | Sometimes — an inbox table for deduplication | One attempt |
| **Action** | Definition (effectful procedure) | Name (`NotifyRiderAction`) | No — code; its *effects* persist elsewhere | Executes once per successful Transition |
| **Terminal State** | Value, a marked member of the State set | Name | Same `status` column | Absorbing — the Context stops there |
| **Transition Log entry** | Entity, child of Context | `id` + `(context_id, sequence_no)` | Yes — append-only rows | Immutable forever, or until retention purges |

Two entities. One column. Five code artifacts. That is the whole domain model, and it is why a well-built state machine has a surprisingly small schema: `trips` and `transition_log`, not `trips`, `trip_states`, `trip_transitions`, `trip_guards`, and `trip_actions`.

### Where the consistency boundary falls

The Context row plus its newest Transition Log entry must be written in **one transaction**. If the `status` column says `IN_PROGRESS` but no log row records the move into it, the history has lied. If a log row says the Trip started but the `status` column still says `DRIVER_ASSIGNED`, the fast-read summary has lied. Neither is recoverable by inspection, because there is no third source to arbitrate.

Everything outside that boundary — notifying the rider, charging a card, dispensing a coin, publishing a domain event — is an **Action** and is *not* in the same transaction as a matter of physics, since those systems are not in the database. Part IV's [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) is entirely about that gap; here it is enough to place the line.

```mermaid
flowchart TD
    subgraph TX["Single ACID transaction"]
        S1["Read Context FOR UPDATE / by version"]
        S2["Evaluate Guard"]
        S3["UPDATE status, version"]
        S4["INSERT transition_log row"]
        S1 --> S2 --> S3 --> S4
    end
    S4 --> OUT["Commit"]
    OUT --> ACT["Actions fire: notify, charge, dispense,<br/>publish — outside the transaction"]
```

### The Context is a boundary, not a hub

A `Trip` references a rider and a driver; an `Order` references a customer and line items; an `ATM` references a cash inventory. These are *other* aggregates. The state machine does not own them and must not transition them. When completing a Trip needs the driver marked available again, that is a separate aggregate's Transition, invoked through an Action — not a field update inside the Trip's transaction. This is the domain-boundary discipline established in [Part I — Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md), applied concretely: one Transition changes the State of exactly one Context.

### What a State-carrying entity is not

A frequent modelling error is to give each State its own table because different States hold different data: `pin_entry_attempts` for the ATM's `CardInserted` State, `selected_product_id` for the vending machine's `Dispensing` State. This produces a schema where entering a State means inserting into a side table and exiting means deleting from it — and every crash leaves an orphan.

The correct model: State-specific data is **nullable columns on the Context**, or a single `state_data JSONB` column, guarded by the invariant that those columns are only meaningful while the Context occupies the corresponding State. [State](../03-state/README.md) covers how much data a State should carry at all; the answer is usually "less than you think."

## Model / Design

The complete Part II domain model, as classes:

```mermaid
classDiagram
    class Context {
        <<aggregate root>>
        +UUID id
        +Status status
        +long version
        +Instant createdAt
        +Instant updatedAt
        +Instant statusChangedAt
        +handle(Trigger) TransitionResult
    }
    class State {
        <<value / sealed type>>
        +String name
        +boolean terminal
        +onEntry(Context)
        +onExit(Context)
    }
    class Transition {
        <<definition>>
        +State from
        +State to
        +TriggerType trigger
        +Guard guard
        +List~Action~ actions
    }
    class Guard {
        <<pure predicate>>
        +evaluate(Context, Trigger) GuardResult
    }
    class Trigger {
        <<message>>
        +String triggerId
        +TriggerType type
        +Map payload
        +Instant requestedAt
    }
    class Action {
        <<effect>>
        +execute(Context, Trigger)
    }
    class TransitionLogEntry {
        <<entity, child>>
        +UUID id
        +UUID contextId
        +long sequenceNo
        +Status fromStatus
        +Status toStatus
        +TriggerType trigger
        +Instant occurredAt
    }

    Context "1" --> "1" State : occupies (persisted as status)
    Context "1" --> "0..*" TransitionLogEntry : appends
    Transition "1" --> "1" State : from
    Transition "1" --> "1" State : to
    Transition "1" --> "0..1" Guard : permitted by
    Transition "1" --> "0..*" Action : fires
    Trigger ..> Transition : selects
    Transition ..> TransitionLogEntry : records
```

The dashed arrows are the ones to internalise. A Trigger *selects* a Transition (by matching current State + trigger type); a taken Transition *records* a Transition Log entry. Neither is an ownership relationship.

And the same model as persisted tables — note how much of the class diagram simply vanishes, because definitions do not get tables:

```mermaid
erDiagram
    CONTEXT ||--o{ TRANSITION_LOG : "appends"
    CONTEXT ||--o| PENDING_TIMER : "may schedule"
    CONTEXT {
        uuid id PK
        varchar status
        bigint version
        jsonb state_data
        timestamptz created_at
        timestamptz updated_at
        timestamptz status_changed_at
    }
    TRANSITION_LOG {
        uuid id PK
        uuid context_id FK
        bigint sequence_no
        varchar from_status
        varchar to_status
        varchar trigger
        varchar trigger_id
        jsonb metadata
        timestamptz occurred_at
    }
    PENDING_TIMER {
        uuid id PK
        uuid context_id FK
        varchar expected_status
        varchar timeout_trigger
        timestamptz fire_at
        varchar status
    }
```

`PENDING_TIMER` is introduced properly in [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md); it appears here only so the reader knows the full table inventory of a mature state machine is three tables, not one and not ten.

### Reading the model across four domains

| | Context | State set | Trigger source | Terminal States | Log volume per Context |
|---|---|---|---|---|---|
| Vending Machine | `VendingMachine` | Idle, HasMoney, Dispensing, OutOfService | User buttons, coin sensor | none (loops forever) | high, continuous |
| Traffic Light | `TrafficLight` | Red, Green, Yellow | timer, sensor, preemption | none | very high — usually sampled, not logged in full |
| ATM | `ATM` + `Withdrawal` | Idle, CardInserted, Authenticated, Dispensing | card reader, keypad, host reply | per-`Withdrawal`: Completed, Failed | moderate |
| Trip | `Trip` | Requested, DriverAssigned, InProgress, Completed, Cancelled | rider app, driver app, timers | Completed, Cancelled | low, ~6 rows |

The `Trip` row is the running example for the rest of Part II, so it is worth having its machine in view from the start. Every edge is labelled with its Trigger, and Guards appear in square brackets:

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> Cancelled : cancel [byRider]
    DriverAssigned --> InProgress : startTrip [driverAtPickup]
    DriverAssigned --> Requested : driverCancels [reassignAllowed]
    DriverAssigned --> Cancelled : cancel
    InProgress --> Completed : completeTrip [atDropoff]
    InProgress --> Cancelled : cancel [operatorOverride]
    Completed --> [*]
    Cancelled --> [*]
```

Two things fall out of this table. First, long-lived cyclic machines (vending, traffic) have no Terminal State and unbounded log growth — retention and partitioning are mandatory, not optional. Second, the ATM row shows that one physical device can host *two* Contexts at different granularities: the session-scoped machine State and the per-transaction `Withdrawal` lifecycle. Conflating them is the classic ATM design error, examined in the [ATM case study](../../part-6-case-studies/03-atm-system/README.md).

## Code

The aggregate root, shown as the shape only — the behaviour arrives in [Context](../02-context/README.md):

```java
package com.handbook.statemachine.domain;

// The aggregate root. Owns its status, its version, and its log.
public interface StateMachineContext<S extends Enum<S>> {

    UUID id();

    /** The persisted Status value; the in-memory State object is derived from it. */
    S status();

    /** Optimistic-locking counter; see Part IV. */
    long version();

    /** Append-only child collection, ordered by sequenceNo. */
    List<TransitionLogEntry> transitionLog();
}
```

The machine definition, which no Context instance owns:

```java
/** Shared, immutable, one instance per domain — not per Context. */
public interface StateMachineDefinition<S extends Enum<S>, T extends Enum<T>> {

    Optional<TransitionDefinition<S, T>> find(S from, T trigger);

    Set<T> permittedTriggers(S from);

    boolean isTerminal(S state);
}
```

The distinction is enforced by the type system: nothing in `StateMachineDefinition` takes an `id`, and nothing in `StateMachineContext` can enumerate rules. A Context cannot invent a Transition, and a definition cannot remember anything about a particular Trip.

## Database

The minimal two-table core, with `trips` as the concrete Context. Per the style guide the current-state column is `status`, never `state`:

```sql
CREATE TABLE trips (
    id                 UUID PRIMARY KEY,
    rider_id           UUID        NOT NULL,
    driver_id          UUID,                    -- null until DRIVER_ASSIGNED
    status             VARCHAR(32) NOT NULL,
    version            BIGINT      NOT NULL DEFAULT 0,
    state_data         JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT trips_status_valid CHECK (status IN
        ('REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS','COMPLETED','CANCELLED')),
    CONSTRAINT trips_driver_required CHECK (
        status IN ('REQUESTED','CANCELLED') OR driver_id IS NOT NULL)
);

CREATE TABLE transition_log (
    id            UUID PRIMARY KEY,
    context_id    UUID        NOT NULL REFERENCES trips(id),
    sequence_no   BIGINT      NOT NULL,
    from_status   VARCHAR(32),                 -- null for the initial Transition
    to_status     VARCHAR(32) NOT NULL,
    trigger       VARCHAR(64) NOT NULL,
    trigger_id    VARCHAR(128),                -- idempotency key, see Part IV
    actor         VARCHAR(128),
    metadata      JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT transition_log_seq_unique UNIQUE (context_id, sequence_no)
);

-- The hot path: "give me this Context's history, newest first".
CREATE INDEX idx_transition_log_context ON transition_log (context_id, sequence_no DESC);

-- Operational path: "how many Contexts are stuck in this Status?"
CREATE INDEX idx_trips_status_changed ON trips (status, status_changed_at)
    WHERE status NOT IN ('COMPLETED','CANCELLED');
```

Three deliberate choices. The `CHECK` on `status` means the database rejects a Status the application does not know about — cheap insurance against a bad deployment writing garbage, at the cost of a migration when a State is added. The `UNIQUE (context_id, sequence_no)` makes the log's ordering a database guarantee rather than an application convention, and makes concurrent double-appends fail loudly. And the partial index on `trips` excludes Terminal States, because the only reason to scan by Status is to find Contexts that are still moving — a full index would be dominated by millions of completed rows nobody queries that way.

Notice what has no table: no `states`, no `transitions`, no `guards`. Adding a Guard is a code change and a deploy, not a schema change.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Transition definitions | In code (enum/sealed types) | In a config table, loaded at runtime | Code by default; table only when non-engineers must edit the machine (workflow products) |
| Context ↔ Transition Log write | One transaction | Log written asynchronously | One transaction, always — a divergent log is unrecoverable |
| State-specific data | Nullable columns on Context | `state_data JSONB` | JSONB when more than ~3 States carry distinct data; nullable columns when few and queryable |
| Status column | `VARCHAR` + `CHECK` | Postgres `ENUM` type | `VARCHAR` + `CHECK` — adding a value to a PG enum is awkward to roll back |
| Number of aggregates | One Context per domain concept | One Context per physical device | Per domain concept; a device hosting several lifecycles needs several Contexts (see ATM) |
| Log retention | Keep forever | Partition + purge | Partition by time for cyclic machines; keep forever for financial/regulated Contexts |

## Interview Angle

- Ask a candidate to draw the schema for a lifecycle system and watch how many tables appear. Five or more usually means they have modelled *rules* as *data* — a `guards` table is a red flag unless the product explicitly sells runtime-configurable workflows.
- The strongest early signal is spontaneously separating "the Transition rule" from "the record that a Transition happened." Candidates who name both a `status` column and a `transition_log` table without prompting are showing they have operated such a system, not just read about one.
- "Where is the transaction boundary?" is the question that separates levels. The answer is: Context row + log row inside; Actions outside; and the gap between them is a real correctness problem, not an oversight.
- A candidate who wants the Transition to also update the driver's availability inside the same transaction is leaking the aggregate boundary. Push back and see whether they reach for an Action plus eventual consistency.
- Cyclic machines with no Terminal State (traffic light, vending machine) are a good probe for whether the candidate thinks about unbounded log growth.

## Key Takeaways

- The Context is the only aggregate root; the Transition Log entry is its only child entity. Everything else in the state-machine vocabulary is a definition or a momentary value.
- A Transition is a shared *rule*; a Transition Log entry is an instance-specific *record*. Conflating them produces per-row rule tables and unmaintainable schemas.
- Context row and Transition Log row are written in one transaction. Actions execute outside it, which is why Part IV exists.
- One Transition changes the State of exactly one Context; other aggregates are moved by Actions, not by reaching across the boundary.
- The mature table inventory is three tables — Context, `transition_log`, and pending timers — not one, and not ten.
- Next: [Context](../02-context/README.md) gives the aggregate root its behaviour and explains why it must delegate rather than decide.
