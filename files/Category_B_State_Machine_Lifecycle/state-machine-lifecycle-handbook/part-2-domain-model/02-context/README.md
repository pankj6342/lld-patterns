# Context

> The object whose lifecycle this is: what it owns, what it must delegate, and why the Context class is the place bad state-machine designs go to die.

**Depends on:** [Entities, Aggregates, Relationships](../01-entities-aggregates-relationships/README.md), [Part I — Understanding State-Machine Systems](../../part-1-foundations/01-understanding-state-machine-systems/README.md), [Part I — Universal Lifecycle Pattern](../../part-1-foundations/02-universal-lifecycle-pattern/README.md)
**Used by:** [State](../03-state/README.md), [Transition](../04-transition/README.md), [Transition Log and History](../09-transition-log-and-history/README.md), [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md)

## Core Idea

The Context is the entity that *has* a lifecycle — a `VendingMachine`, an `ATM`, a `Trip`, an `Order`. It owns three things and only three things: its identity, its current State, and its history. Its defining discipline is negative: the Context does not decide what happens next. It receives a Trigger, hands it to whatever State it currently occupies (or to the machine definition), and applies the outcome. The moment the Context starts containing `if (status == X) ... else if (status == Y)`, the design has collapsed back into the procedural code the state machine was supposed to replace.

## Concept

### Why the Context exists as a separate object at all

A naive design has no Context. It has a `Trip` row and a service full of methods that read `trip.status`, branch on it, and write a new value. This works until the third State is added, and then fails for a specific structural reason: the knowledge of "what is allowed now" is scattered across every method that touches the row. Adding a State requires finding and editing every branch, and nothing tells the developer when one has been missed.

Introducing an explicit Context inverts the dependency. Instead of *N* service methods each knowing about *M* States, there is one Context that knows about one current State, and *M* State representations that each know their own allowed moves. The change from *N × M* branches to *N + M* declarations is why the abstraction pays for itself, and it is the same argument [Part I — State Models](../../part-1-foundations/04-state-models/README.md) makes about explicit versus implicit modelling.

```mermaid
flowchart LR
    subgraph Bad["Without a Context"]
        S1["assignDriver()"] --> IF1["if status == ...<br/>else if ..."]
        S2["startTrip()"] --> IF2["if status == ...<br/>else if ..."]
        S3["complete()"] --> IF3["if status == ...<br/>else if ..."]
    end
    subgraph Good["With a Context"]
        TR["Trigger"] --> CTX["Trip (Context)<br/>status, version"]
        CTX --> ST["current State decides"]
        ST --> RES["new Status + Actions"]
    end
```

### The three responsibilities

**Identity and lifetime.** The Context has a stable `id` that outlives every State it passes through. This is what makes "how did Trip 42 get here" a meaningful question, and why the Transition Log keys on `context_id`.

**Holding the current State.** The Context stores exactly one State at a time. In the database this is the `status` column; in memory it may be an enum value or a resolved `State` object. There is never more than one current State (a Context in two States simultaneously is a modelling error — see the discussion of parallel regions in [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md)).

**Delegating behaviour.** The Context exposes domain-meaningful methods (`insertMoney`, `selectProduct`, `assignDriver`) that immediately delegate. It does not implement them.

Everything else a Context appears to do is one of those three in disguise. Persisting itself is infrastructure, not a responsibility of the domain object. Firing Actions is orchestration, and belongs to whatever applies the Transition, not to the Context (see [Action](../07-action/README.md)).

### What the Context must not accumulate

The "God Context" is the dominant failure mode of state-machine code in the wild. It happens gradually, and each individual step looks reasonable:

1. A Guard is inlined into a Context method because "it's only one `if`."
2. An Action is inlined because "the Context already has the fields it needs."
3. A second Trigger reuses the first method with a boolean parameter.
4. State-specific data accumulates as nullable fields, all mutually exclusive, none documented.
5. Six months later, the Context is 1,200 lines, every method starts with a status check, and no one can enumerate the machine's legal moves without reading all of it.

The countermeasure is a rule that is easy to review: **no Context method contains a conditional on its own `status`.** A status check is either (a) a Guard, which belongs in a Guard object, or (b) a legality check of "is this Trigger allowed from here at all," which belongs in the Transition definition. If a Context method needs to branch on status, the branch is in the wrong place.

### Context fields that are always present

Four field groups recur in every well-built Context regardless of domain, and their absence is diagnostic.

`status` is the persisted current State. `version` is the optimistic-locking counter — its presence in the *domain model*, not just the ORM mapping, signals that concurrent Triggers are expected; Part IV's [Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) develops this.

`status_changed_at` is separate from `updated_at` and both are needed. `updated_at` changes when any field changes; `status_changed_at` changes only on a Transition. Every timeout rule, every "stuck in state" alert, and every duration metric reads `status_changed_at`. Systems that store only `updated_at` discover this during their first incident, when an unrelated field update has silently reset every timeout clock.

`state_data` holds whatever the current State needs and no other State does. Whether this is nullable columns or a JSONB blob is a schema decision covered below; conceptually it is "the payload of the current State."

### The Context is not a service

A `Trip` should not hold a `PaymentGateway`, a `NotificationClient`, or a `TripRepository`. If it does, the aggregate can no longer be constructed in a test without a Spring container, and — more importantly — the Context has acquired the ability to cause external effects during its own state change, which makes the transaction boundary from [Chapter 1](../01-entities-aggregates-relationships/README.md) unenforceable.

The Context returns a *description* of what should happen; the surrounding service performs it. This keeps the domain object pure, synchronous, and trivially unit-testable, and it is what makes the Action ordering rules in [Action](../07-action/README.md) implementable at all.

```mermaid
stateDiagram-v2
    [*] --> Idle : powerOn
    Idle --> HasMoney : insertMoney [amount > 0]
    HasMoney --> HasMoney : insertMoney
    HasMoney --> Dispensing : selectProduct [inStock && balance >= price]
    HasMoney --> Idle : cancel
    Dispensing --> Idle : dispenseComplete
    Dispensing --> OutOfService : dispenserFault
    Idle --> OutOfService : maintenanceMode
    OutOfService --> Idle : serviceComplete [inventoryRestocked]
```

The `VendingMachine` Context behind this diagram holds `status`, `balanceCents`, `selectedProductId`, and `version`. Note that `balanceCents` is meaningful in `HasMoney` and `Dispensing` but must be zero in `Idle`, and `selectedProductId` is meaningful only in `Dispensing`. Those are State-scoped invariants on Context fields, and expressing them is the Context's one legitimate use of its own status: as a `CHECK` constraint or an `assertInvariants()` method, not as control flow.

## Model / Design

### Fields

| Field | Type | Required | Notes |
|---|---|---|---|
| `id` | UUID | Yes | Stable across the whole lifecycle; the Transition Log's foreign key |
| `status` | Status (enum-backed) | Yes | The persisted current State. Exactly one value at a time |
| `version` | long | Yes | Optimistic-locking counter, starts at 0, incremented on every Transition |
| `stateData` | Map / JSONB | No | Data meaningful only in the current State |
| `createdAt` | Instant | Yes | Set once; never modified |
| `updatedAt` | Instant | Yes | Any field change |
| `statusChangedAt` | Instant | Yes | Only Transitions; drives timeouts and duration metrics |
| `correlationId` | String | No | Ties this Context's lifecycle to an upstream business flow |
| domain references | UUID FKs | Varies | `rider_id`, `driver_id`, `account_id` — pointers to *other* aggregates, never owned |
| domain payload | Varies | Varies | `pickupLocation`, `fareCents`, `balanceCents` — the business data the lifecycle is about |

### Relationships

| Related concept | Cardinality | Direction | Nature |
|---|---|---|---|
| [State](../03-state/README.md) | 1 current | Context → State | Occupies; persisted as `status` |
| [Transition Log entry](../09-transition-log-and-history/README.md) | 0..* | Context → log | Owns; append-only children |
| [Transition](../04-transition/README.md) definition | many | Definition → Context | Applied to; not owned |
| [Trigger](../06-trigger-and-event/README.md) | 0..* over time | Trigger → Context | Addressed to exactly one Context |
| Pending timer | 0..1 typically | Context → timer | Owns; cancelled on Transition ([Ch 10](../10-timeout-and-timer-driven-transitions/README.md)) |
| Other aggregates | 0..* | Context → FK | References only; moved via Actions |

### Alternative models

**Anemic Context.** `status` is a plain field with getters and setters; all logic lives in a service. Common in CRUD-shaped codebases. Acceptable only when the machine has three States and one Trigger; it degrades exactly as described above.

**Context-as-State-holder with State-pattern delegation.** The Context holds a `State` object and forwards every call. This is the Gang of Four shape, developed in [Part V — State Pattern](../../part-5-design-patterns/01-state-pattern/README.md). Best when States carry distinct data and behaviour.

**Context-plus-external-engine.** The Context holds only `status` and `version`; a `StateMachineDefinition` (table or DSL) decides everything. Best when the machine must be reconfigurable without a deploy, and the shape used by workflow engines. Compared in [Part III — State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md).

**Event-sourced Context with no status column.** Current State is a fold over the Transition Log; the Context is a projection. Maximum auditability, higher read cost, and no single row to lock. Covered in [Part IV — Event Sourcing for State History](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md).

## Code

The domain object. It has no repository, no gateway, no `if (status == ...)`:

```java
package com.handbook.statemachine.domain.trip;

import java.time.Instant;
import java.util.UUID;

public final class Trip {

    private final UUID id;
    private TripStatus status;
    private long version;
    private Instant statusChangedAt;

    private final UUID riderId;
    private UUID driverId;          // meaningful from DRIVER_ASSIGNED onward
    private Long fareCents;         // meaningful only in COMPLETED

    // ... createdAt, updatedAt, locations elided

    /**
     * The only mutator of status. Called by the transition applier after a
     * Transition has been selected and its Guard has passed — never by callers
     * who have decided for themselves what the next Status should be.
     */
    void applyTransition(TripStatus to, Instant at) {
        this.status = to;
        this.statusChangedAt = at;
        this.version++;
    }

    /** State-scoped invariants, asserted after every Transition. */
    void assertInvariants() {
        boolean driverRequired = switch (status) {
            case REQUESTED, CANCELLED -> false;
            case DRIVER_ASSIGNED, IN_PROGRESS, COMPLETED -> true;
        };
        if (driverRequired && driverId == null) {
            throw new IllegalStateException("driverId required in " + status);
        }
        if (status == TripStatus.COMPLETED && fareCents == null) {
            throw new IllegalStateException("fare must be set before COMPLETED");
        }
    }

    public TripStatus status() { return status; }
    public long version() { return version; }
}
```

`applyTransition` is package-private on purpose: only the applier in the same package can move the Trip, so no controller or unrelated service can assign a Status directly. The exhaustive `switch` in `assertInvariants` is the Java 21 payoff — adding a Status to `TripStatus` makes this method fail to compile until the new State's invariant is stated, which is exactly the "nothing tells the developer when a branch has been missed" problem, solved by the compiler.

The Context's public API expresses domain intent and returns a description, not an effect:

```java
public interface TripCommands {

    /** Returns what happened; performs no I/O and fires no Action. */
    TransitionResult assignDriver(UUID driverId);

    TransitionResult startTrip();

    TransitionResult complete(long fareCents);

    TransitionResult cancel(CancellationReason reason);
}

public record TransitionResult(
        TripStatus fromStatus,
        TripStatus toStatus,
        TriggerType trigger,
        List<ActionRequest> actions   // to be executed after commit
) { }
```

Because `TransitionResult` carries the Actions rather than executing them, the Context stays free of infrastructure and the applier controls ordering and transaction placement — the arrangement [Action](../07-action/README.md) depends on.

## Database

```sql
CREATE TABLE vending_machines (
    id                  UUID PRIMARY KEY,
    location_code       VARCHAR(32) NOT NULL,
    status              VARCHAR(24) NOT NULL DEFAULT 'IDLE',
    version             BIGINT      NOT NULL DEFAULT 0,
    balance_cents       INTEGER     NOT NULL DEFAULT 0,
    selected_product_id UUID,
    state_data          JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT vm_status_valid CHECK (status IN
        ('IDLE','HAS_MONEY','DISPENSING','OUT_OF_SERVICE')),

    -- State-scoped invariants enforced in the database.
    CONSTRAINT vm_balance_zero_when_idle CHECK (
        status <> 'IDLE' OR balance_cents = 0),
    CONSTRAINT vm_selection_only_when_dispensing CHECK (
        status = 'DISPENSING' OR selected_product_id IS NULL),
    CONSTRAINT vm_balance_non_negative CHECK (balance_cents >= 0)
);

CREATE INDEX idx_vm_status ON vending_machines (status);

-- "Which machines have been mid-transaction too long?" — the stuck-Context query.
CREATE INDEX idx_vm_stuck ON vending_machines (status, status_changed_at)
    WHERE status IN ('HAS_MONEY','DISPENSING');
```

The three `CHECK` constraints are the important part. They encode the State-scoped invariants that the Context asserts in memory, so a bug in one code path cannot leave a row claiming to be `IDLE` while holding a customer's money. This is cheap — constraints are evaluated per write on a single row — and it converts a silent data-corruption class into a loud constraint violation.

The optimistic-locking update, shown here so the `version` column's purpose is concrete:

```sql
UPDATE vending_machines
   SET status = 'DISPENSING',
       selected_product_id = $1,
       version = version + 1,
       status_changed_at = now(),
       updated_at = now()
 WHERE id = $2
   AND version = $3;      -- zero rows affected => concurrent Transition, retry or reject
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Where legality is decided | Inside Context methods | In Transition definitions consulted by the Context | Transition definitions; a Context branching on its own status is the anti-pattern |
| State-specific data | Typed nullable columns | `state_data JSONB` | Typed columns for fields that are queried or constrained; JSONB for the long tail |
| `updatedAt` vs `statusChangedAt` | One timestamp | Both | Both — timeouts and duration metrics need a timestamp unrelated field writes cannot reset |
| Dependencies in the Context | Inject services for Actions | Return `ActionRequest` descriptions | Return descriptions; keeps the aggregate pure and the transaction boundary honest |
| Invariant enforcement | Application only | Application + DB `CHECK` | Both; DB constraints catch the code path nobody tested |
| Mutator visibility | Public setter for `status` | Package-private `applyTransition` | Package-private — a public status setter makes every Guard bypassable |
| Context granularity | One per physical thing | One per lifecycle | One per lifecycle; a device with a session lifecycle *and* a transaction lifecycle needs two Contexts |

## Interview Angle

- "Where does the business rule live?" A candidate who puts Guards inside Context methods has understood the State pattern's syntax but not its point. Probe by adding a fifth State and asking what changes.
- The `version` field is a strong signal. Volunteering it before being asked about concurrency indicates production experience; being unable to explain what it protects indicates the opposite.
- Distinguishing `updatedAt` from `statusChangedAt` is a small detail that reliably separates candidates who have debugged a timeout bug from those who have not.
- If the candidate injects a `NotificationService` into the aggregate, ask how they would unit-test a cancellation. The awkwardness of the answer usually leads them to the returned-description model on their own.
- Watch for a Context that mutates another aggregate. "Completing the Trip also frees the driver" is correct as a business statement and wrong as a transaction — the follow-up is whether they reach for an Action and eventual consistency.

## Key Takeaways

- The Context owns identity, current State, and history. It does not own the rules.
- The reviewable rule: no Context method branches on its own `status` for control flow. Such a branch is a misplaced Guard or a misplaced Transition definition.
- `status`, `version`, `statusChangedAt` and `updatedAt` are all mandatory; the last two are not redundant.
- Keep infrastructure out of the aggregate. The Context returns a description of what should happen; the applier performs it after commit.
- State-scoped invariants belong in both an exhaustive `switch` and a DB `CHECK` constraint — the compiler catches the missing case, the constraint catches the untested path.
- One Context per lifecycle, not per physical device.
- Next: [State](../03-state/README.md) decides what a State actually *is* in code — enum, class, or sealed interface — and how much data it may carry.
