# State Models

> The four shapes a State can take in code, how to decide whether something is a State or just a field, and why State and Status are not the same thing.

**Depends on:** [Understanding State-Machine Systems](../01-understanding-state-machine-systems/README.md), [Universal Lifecycle Pattern](../02-universal-lifecycle-pattern/README.md), [Classification Framework](../03-classification-framework/README.md)
**Used by:** [Transition Models](../05-transition-models/README.md), [State](../../part-2-domain-model/03-state/README.md), [State Pattern](../../part-5-design-patterns/01-state-pattern/README.md)

## Core Idea

A State is a discrete, named condition that fully determines which operations the Context currently permits. In code it can take four shapes — a bare enum constant, an enum carrying behavior, a class implementing a State interface, or a sealed interface whose implementations carry per-State data — and the choice is driven by two questions: does behavior vary per State, and does *data* vary per State.

Getting the State/field boundary right matters more than the shape. Most unmanageable state diagrams are unmanageable because quantities and attributes were promoted into States. The discipline is: **a State is a phase of life; everything else is Context data that Guards read.**

## Concept

### The State/field boundary

Given a candidate property, four tests decide whether it is a State or a field on the Context.

**Does it change the set of permitted operations, discontinuously?** A trip's `driverId` does not change what operations are legal — `startTrip` is illegal before assignment because the *phase* is `Requested`, not because the field is null. The phase is the State; the field is a consequence of having entered it. Conversely, `Cancelled` changes the permitted operation set to the empty set. That is a State.

**Is it a quantity?** Balance, elapsed seconds, retry count, temperature, floor number. Quantities are always fields. A vending machine does not have a State per rupee amount; it has `HasMoney` and a `balance` field that Guards compare against a price. Promoting quantities to States is what makes a state space unbounded, as [Classification Framework](../03-classification-framework/README.md) established.

**Would two candidate States have identical outgoing edges and identical entry/exit Actions?** If so they are one State plus a discriminating field. `CancelledByRider` and `CancelledByDriver` both have no outgoing edges and both issue the same refund; they are `Cancelled` with a `cancelled_by` field. But `Cancelled` and `Expired` differ in downstream billing consequence, so they are two States.

**Is the set small, named, and closed?** A State set should be enumerable by a domain expert and stable across releases. If the "States" come from a database table that operators edit, that is configuration driving a generic engine — a legitimate design, covered in [the Generic State Machine Engine case study](../../part-6-case-studies/12-generic-state-machine-engine/README.md) — but it is not a compile-time State set and cannot be exhaustively switched over.

Applied to a vending machine, the boundary falls out cleanly:

| Property | State or field | Why |
|---|---|---|
| Accepting coins / dispensing / faulted | **State** | Determines which methods are legal |
| `balance` | Field | Quantity; read by Guards |
| `selectedProductId` | Field | Data acquired on entering a State |
| `inventory` | Field (own aggregate) | Quantity per product; read by Guards |
| Out of stock for *all* products | **State** (`OutOfService`) | Changes the permitted operation set: refuse coins entirely |
| Out of stock for *one* product | Field | Only affects a Guard on one selection, not the operation set |

The last two rows are the subtle pair, and they show the test doing real work. One product being unavailable is data that a Guard consults. *Every* product being unavailable changes what the machine will accept at all — it should stop taking money — which is a phase change, and therefore a State.

### State versus Status

These are different concepts and the book never conflates them. **State** is internal: the condition that determines permitted behavior. **Status** is external: a label shown to a user or reported to an analytics system. The mapping is many-to-one, and pretending it is one-to-one causes two distinct kinds of damage.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip
    Requested --> Matching : searchStarted
    Matching --> DriverAssigned : driverAccepted [driverAvailable]
    DriverAssigned --> DriverEnRoute : driverStartedMoving
    DriverEnRoute --> DriverArrived : geofenceEntered [withinPickupRadius]
    DriverArrived --> InProgress : riderPickedUp
    InProgress --> Completed : dropoffConfirmed
    Completed --> [*]
```

Seven internal States; the rider's app shows three Status labels: *Finding a driver* (`Requested`, `Matching`), *Driver on the way* (`DriverAssigned`, `DriverEnRoute`, `DriverArrived`), *On trip* (`InProgress`), *Complete* (`Completed`). The internal split exists because those States have different Guards and different timeout behavior — `DriverEnRoute` has a 10-minute timer, `DriverArrived` has a 5-minute one with a waiting-fee Action. Collapsing them would destroy real behavior to satisfy a UI concern.

The two failure modes are symmetric. **Collapsing States to match the UI** means internal behavior that needed distinguishing no longer can be. **Exposing internal States directly as the API contract** freezes the internal model: adding `DriverArrived` becomes a breaking API change, because clients switch on the raw value. The correct arrangement is an explicit projection, owned by the presentation layer:

```java
public enum RiderVisibleStatus { FINDING_DRIVER, DRIVER_ON_THE_WAY, ON_TRIP, COMPLETE, CANCELLED }

public static RiderVisibleStatus project(TripStatus internal) {
    return switch (internal) {
        case REQUESTED, MATCHING                              -> RiderVisibleStatus.FINDING_DRIVER;
        case DRIVER_ASSIGNED, DRIVER_EN_ROUTE, DRIVER_ARRIVED -> RiderVisibleStatus.DRIVER_ON_THE_WAY;
        case IN_PROGRESS                                      -> RiderVisibleStatus.ON_TRIP;
        case COMPLETED                                        -> RiderVisibleStatus.COMPLETE;
        case CANCELLED, EXPIRED                               -> RiderVisibleStatus.CANCELLED;
    };
}
```

The exhaustive `switch` is the enforcement mechanism: adding an internal State fails compilation until someone decides what riders should see. That is exactly the review conversation that should happen, and the compiler schedules it.

### Naming States

States are named as **conditions**, not as actions: `Dispensing`, not `Dispense`; `Authenticated`, not `Authenticate`; `PastDue`, not `MarkPastDue`. The reliable grammatical forms are the past participle (`Paid`, `Cancelled`, `Delivered`), the present participle for an ongoing phase (`Dispensing`, `Matching`, `Charging`), and the adjective (`Idle`, `Active`, `PastDue`).

Two naming traps. **A State named after its Trigger** (`DriverAcceptedState`) conflates the edge with the node, and breaks as soon as a second edge leads into the same State. **A State named after its Action** (`SendingReceiptState`) turns a consequence into a phase, and produces States that exist for milliseconds and clutter both the diagram and the log — the receipt is an Action on entering `Completed`, not a State of its own.

### Shape 1 — Bare enum

The default, and correct more often than pattern enthusiasts admit. Behavior lives in the service or in a transition table; the enum is purely an identity.

```java
public enum TripStatus { REQUESTED, MATCHING, DRIVER_ASSIGNED, DRIVER_EN_ROUTE,
                         DRIVER_ARRIVED, IN_PROGRESS, COMPLETED, CANCELLED, EXPIRED }
```

Choose this when the State set is flat, no per-State data differs, and behavior is best read as a table of edges rather than as polymorphism. It persists trivially (one `VARCHAR`), serializes trivially, and is exhaustively switchable. Its limitation is that behavior lives elsewhere, so "what can happen in `DriverArrived`?" is answered by consulting the table rather than by opening a class.

### Shape 2 — Enum carrying behavior

A Java enum can declare abstract methods, giving per-constant behavior while retaining a closed set, ordinal identity, and free serialization.

```java
public enum TrafficLightState {
    RED    { public TrafficLightState next() { return GREEN;  } public int durationSeconds() { return 45; } },
    GREEN  { public TrafficLightState next() { return YELLOW; } public int durationSeconds() { return 40; } },
    YELLOW { public TrafficLightState next() { return RED;    } public int durationSeconds() { return 5;  } };

    public abstract TrafficLightState next();
    public abstract int durationSeconds();
}
```

This is the right shape for cyclic, timer-driven machines where each State's behavior is a small, self-contained rule and there is genuinely no per-State data. It is the cleanest expression of the traffic light in Java, and it is a strictly better answer than three classes implementing an interface, because the closed set is enforced by the language and persistence is a single name.

Its limit is dependency injection. An enum constant cannot receive a repository or a payment client, so any State whose behavior needs collaborators forces either static access (bad) or a parameter on every method (workable: `next(TrafficLightContext ctx)`), and beyond a couple of collaborators it becomes awkward. That is where Shape 3 starts winning.

### Shape 3 — Class implementing a State interface

The Gang of Four State pattern. Each State is a class; the Context delegates every operation to its current State instance.

```mermaid
classDiagram
    class VendingMachine {
        -VendingMachineState currentState
        -long balanceMinor
        -Inventory inventory
        +insertMoney(long)
        +selectProduct(String)
        +cancel()
        +setState(VendingMachineState)
    }
    class VendingMachineState {
        <<interface>>
        +insertMoney(VendingMachine, long)
        +selectProduct(VendingMachine, String)
        +cancel(VendingMachine)
        +name() String
    }
    VendingMachine --> VendingMachineState : delegates to
    VendingMachineState <|.. IdleState
    VendingMachineState <|.. HasMoneyState
    VendingMachineState <|.. DispensingState
    VendingMachineState <|.. OutOfServiceState
```

The structural benefit is that "what can happen in `HasMoney`?" is answered by opening `HasMoneyState` — behavior is co-located with the State it belongs to, and the illegal operations are visibly the ones that throw. The structural cost is that the *whole machine* is no longer visible in one place: the edge set is distributed across N classes, and answering "who can reach `Dispensing`?" requires reading all of them. That inversion — per-State clarity at the expense of whole-graph clarity — is the central tradeoff, and it is why [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) exists as its own chapter.

Classes also make State instances injectable, which is what makes this shape necessary when States need collaborators. Keep them stateless singletons: a State object holding mutable data is a bug, because the data belongs to the Context.

### Shape 4 — Sealed interface with per-State data

Java 21's sealed interfaces are the right shape when different States carry *different data*. This is not a stylistic upgrade over enums; it solves a specific problem — fields that are meaningful in only some States.

The problem, in the enum model:

```java
class Trip {
    TripStatus status;
    UUID driverId;         // null unless assigned or later
    Instant startedAt;     // null unless started or later
    Long fareMinor;        // null unless completed
    String cancelReason;   // null unless cancelled
}
```

Every field is nullable, every read site needs a null check, and the type system says nothing about which combinations are legal. The `CHECK` constraints from [Understanding State-Machine Systems](../01-understanding-state-machine-systems/README.md) can enforce it in the database, but the Java model remains a bag of maybes.

The sealed version makes illegal combinations unrepresentable:

```java
public sealed interface TripState
        permits Requested, DriverAssigned, InProgress, Completed, Cancelled {
    String name();
    default boolean isTerminal() { return false; }
}

public record Requested(Instant requestedAt, Location pickup) implements TripState {
    public String name() { return "REQUESTED"; }
}

public record DriverAssigned(UUID driverId, Instant assignedAt, Location pickup)
        implements TripState {
    public String name() { return "DRIVER_ASSIGNED"; }
}

public record InProgress(UUID driverId, Instant startedAt, Location pickup)
        implements TripState {
    public String name() { return "IN_PROGRESS"; }
}

public record Completed(UUID driverId, Instant startedAt, Instant endedAt, Money fare)
        implements TripState {
    public String name() { return "COMPLETED"; }
    public boolean isTerminal() { return true; }
}

public record Cancelled(Instant cancelledAt, CancelledBy by, String reason)
        implements TripState {
    public String name() { return "CANCELLED"; }
    public boolean isTerminal() { return true; }
}
```

There is no `Trip` that is `InProgress` without a `startedAt`, and no `Completed` without a `fare` — not by convention, but because the constructor requires them. Consumers use exhaustive pattern-matching switches, and record deconstruction gives the per-State fields directly:

```java
public String describe(TripState state) {
    return switch (state) {
        case Requested(var at, var pickup) ->
                "waiting since %s at %s".formatted(at, pickup);
        case DriverAssigned(var driverId, var at, _) ->
                "driver %s assigned at %s".formatted(driverId, at);
        case InProgress(_, var startedAt, _) ->
                "under way since %s".formatted(startedAt);
        case Completed(_, _, var endedAt, var fare) ->
                "finished %s, fare %s".formatted(endedAt, fare);
        case Cancelled(var at, var by, var reason) ->
                "cancelled by %s at %s: %s".formatted(by, at, reason);
    };
}
```

No `default` branch, no `null` check, and adding a permitted State breaks every switch that must now handle it. That compile-time completeness is the real payoff.

The cost is persistence. A sealed hierarchy does not map to a single column; it maps to a status discriminator plus per-State fields, and reconstructing the State object from a row requires a factory that reads the discriminator and assembles the right record. That mapping code is genuinely additional work, which is why this shape is worth it when per-State data actually differs and is not worth it when every State carries the same fields.

## Model / Design

```mermaid
flowchart TD
    A{Does behavior differ per State?} -->|No| B[Bare enum + transition table]
    A -->|Yes| C{Does data differ per State?}
    C -->|No| D{Do States need<br/>injected collaborators?}
    C -->|Yes| E[Sealed interface + records]
    D -->|No| F[Enum with abstract methods]
    D -->|Yes| G[Classes implementing a State interface]
```

| Shape | Behavior per State | Data per State | Exhaustive switch | Persistence | Injectable | Best for |
|---|---|---|---|---|---|---|
| Bare enum | No (table/service) | No | Yes | Trivial | n/a | Business lifecycles with a table-driven edge set |
| Enum with methods | Yes | No | Yes | Trivial | No | Cyclic, timer-driven machines (traffic light) |
| State interface classes | Yes | Via Context | No | Name mapping | Yes | Rich per-State behavior needing collaborators (ATM, vending) |
| Sealed interface + records | Yes | **Yes** | Yes | Discriminator + per-State columns | Awkward (records) | Lifecycles where fields are State-specific (trip, order) |

The most common correct answer for a persisted backend lifecycle is the bare enum, precisely because the interesting logic lives on the *edges* — Guards and Actions — rather than on the nodes, and edges are better expressed as a table than as polymorphism. The State pattern's popularity in interview answers is partly a historical artifact of teaching material predating enums with behavior.

## Database

The sealed-interface model persists as a discriminator plus State-scoped columns, with constraints that reproduce the type-level guarantees at the storage layer:

```sql
CREATE TABLE trips (
    id             UUID        PRIMARY KEY,
    rider_id       UUID        NOT NULL,
    status         VARCHAR(32) NOT NULL,          -- the discriminator
    pickup_lat     NUMERIC(9,6) NOT NULL,
    pickup_lng     NUMERIC(9,6) NOT NULL,
    requested_at   TIMESTAMPTZ NOT NULL,
    driver_id      UUID,                          -- DRIVER_ASSIGNED onward
    assigned_at    TIMESTAMPTZ,
    started_at     TIMESTAMPTZ,                   -- IN_PROGRESS onward
    ended_at       TIMESTAMPTZ,                   -- COMPLETED only
    fare_minor     BIGINT,                        -- COMPLETED only
    cancelled_by   VARCHAR(16),                   -- CANCELLED only
    cancel_reason  TEXT,
    version        BIGINT      NOT NULL DEFAULT 0,

    CONSTRAINT trips_status_valid CHECK (status IN
        ('REQUESTED','MATCHING','DRIVER_ASSIGNED','DRIVER_EN_ROUTE',
         'DRIVER_ARRIVED','IN_PROGRESS','COMPLETED','CANCELLED','EXPIRED')),

    -- Mirror the record constructors: required fields per State.
    CONSTRAINT trips_assigned_shape CHECK (
        status NOT IN ('DRIVER_ASSIGNED','DRIVER_EN_ROUTE','DRIVER_ARRIVED',
                       'IN_PROGRESS','COMPLETED')
        OR (driver_id IS NOT NULL AND assigned_at IS NOT NULL)),
    CONSTRAINT trips_inprogress_shape CHECK (
        status NOT IN ('IN_PROGRESS','COMPLETED') OR started_at IS NOT NULL),
    CONSTRAINT trips_completed_shape CHECK (
        (status = 'COMPLETED') = (ended_at IS NOT NULL AND fare_minor IS NOT NULL)),
    CONSTRAINT trips_cancelled_shape CHECK (
        (status = 'CANCELLED') = (cancelled_by IS NOT NULL))
);
```

Every constraint above is the SQL translation of a record's required components. Writing them is tedious once and repays itself permanently: a bug that would otherwise produce a completed trip with a null fare becomes a loud constraint violation at the point of the bad write rather than a null-pointer exception in a billing job at 3am.

Two alternatives, both worse in the general case. A `JSONB state_data` column holding the per-State fields avoids the sparse columns but gives up constraints, typed indexes, and SQL-level reporting — acceptable only for a generic engine that cannot know the fields in advance. A table per State with a join is fully normalized and correct, but every read becomes a multi-table `LEFT JOIN` over five tables to reconstruct one object, which is a poor trade for a handful of nullable columns.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Quantity as State | State per value range vs. field read by a Guard | Field. Always. This is what keeps the State set finite |
| Two States with identical edges and Actions | Two States vs. one State + discriminating field | One State + field; distinct States only when downstream consequence differs |
| Internal State exposed via API | Raw internal value vs. projected Status | Projected Status via an exhaustive switch; raw exposure freezes the internal model |
| Default shape for a persisted lifecycle | State pattern classes vs. bare enum + table | Bare enum + table; the interesting logic is on edges, not nodes |
| Per-State data | Nullable fields on the Context vs. sealed interface records | Sealed records when three or more fields are State-scoped; nullable fields below that |
| Per-State data persistence | Sparse nullable columns + `CHECK` vs. `JSONB` vs. table-per-State | Sparse columns with constraints; `JSONB` only for generic engines |
| State naming | Verb (`Dispense`) vs. condition (`Dispensing`) | Condition — participle or adjective; never the Trigger name, never the Action name |

## Interview Angle

- The highest-value thing to say early is the State/field boundary: "balance is not a State, `HasMoney` is." Candidates who put quantities into States produce diagrams that cannot be finished on a whiteboard, and interviewers notice immediately.
- "Would you use the State pattern here?" is often a trap in the sense that "yes, always" is the weaker answer. Naming the alternative — enum plus transition table — and the condition under which each wins (behavior on nodes vs. behavior on edges) is the senior answer.
- Mentioning that internal States and customer-visible Status are a many-to-one projection pre-empts the API-versioning follow-up and demonstrates having shipped a lifecycle whose States changed after launch.
- The sealed-interface answer lands well for Java 21 roles specifically because it addresses a real defect — nullable field soup — rather than being a syntax preference. Being able to say "no `Completed` trip can exist without a fare, by construction" is concrete.
- Expect "what if operations need to add a new State without a deploy?" This is the boundary of the compile-time model, and the honest answer is that a configurable State set trades exhaustive switches and type safety for runtime flexibility, and is only worth it for genuinely multi-tenant workflow products.

## Key Takeaways

- A State is a phase of life that determines the permitted operation set; quantities, identifiers, and timestamps are Context data that Guards read.
- Two candidate States with identical outgoing edges and identical Actions are one State plus a discriminating field.
- State (internal, behavior-determining) and Status (external, reporting) are many-to-one. Project explicitly via an exhaustive switch; never expose internal States as the API contract.
- Name States as conditions — past participle, present participle, or adjective — never after their Trigger or their Action.
- Four shapes: bare enum (edge-driven lifecycles), enum with methods (cyclic timer machines), State interface classes (rich behavior needing collaborators), sealed interface with records (per-State data).
- Sealed interfaces make illegal field combinations unrepresentable and force exhaustive handling at compile time; their cost is a discriminator-plus-columns persistence mapping.
- Reproduce per-State field requirements as SQL `CHECK` constraints so violations surface at the bad write, not in a downstream job.
- Next: [Transition Models](../05-transition-models/README.md) does the same analysis for the edges, which is where the real complexity lives.
