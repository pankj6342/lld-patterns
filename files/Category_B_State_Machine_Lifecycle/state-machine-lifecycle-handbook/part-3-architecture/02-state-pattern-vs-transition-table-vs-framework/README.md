# State Pattern vs Transition Table vs Framework

> Three ways to represent the same machine — as classes, as data, or as a framework's configuration — and how to tell which level of machinery a given lifecycle actually deserves.

**Depends on:** [Part II — State](../../part-2-domain-model/03-state/README.md), [Part II — Transition](../../part-2-domain-model/04-transition/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Part II — Action](../../part-2-domain-model/07-action/README.md), [Part II — Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Layered Architecture for Stateful Systems](../01-layered-architecture-for-stateful-systems/README.md)
**Used by:** [Explicit vs Implicit Modeling](../03-explicit-vs-implicit-modeling/README.md), [Part V — State Pattern](../../part-5-design-patterns/01-state-pattern/README.md), [Part VI — Generic State Machine Engine](../../part-6-case-studies/12-generic-state-machine-engine/README.md)

## Core Idea

The transition-evaluation layer defined in [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md) needs a concrete representation of the machine. There are exactly three families: **behavior as polymorphism** (one class per State), **behavior as data** (a table of `(from, trigger) → (to, guard, actions)`), and **behavior as framework configuration** (Spring Statemachine, Temporal, XState, AWS Step Functions). They are not a progression from naive to sophisticated. They optimize different axes, and picking by prestige rather than by axis is the most common architectural mistake in this problem space.

## Concept

### The matrix that all three representations encode

Every machine is a partial function over *States × Triggers*. The vending machine from the seed material:

|  | insertMoney | selectProduct | dispense | cancel |
|---|---|---|---|---|
| **Idle** | → HasMoney | reject | reject | no-op |
| **HasMoney** | → HasMoney | → Dispensing [inStock ∧ balance ≥ price] | reject | → Idle (refund) |
| **Dispensing** | reject | reject | → Idle [healthy] / → OutOfService [jammed] | reject |
| **OutOfService** | reject | reject | reject | no-op |

The three representations differ only in **where that matrix physically lives**: spread across four Java classes (row-major), held in one collection of records (whole-matrix), or held in a framework's builder DSL / JSON definition (whole-matrix, externally owned).

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> HasMoney : insertMoney [amount > 0]
    HasMoney --> HasMoney : insertMoney [amount > 0]
    HasMoney --> Dispensing : selectProduct [inStock and balance >= price]
    HasMoney --> Idle : cancel
    Dispensing --> Idle : dispense [dispenserHealthy]
    Dispensing --> OutOfService : dispense [dispenserJammed]
    OutOfService --> Idle : serviceComplete [technicianAuthenticated]
```

### Representation 1 — State Pattern: behavior as polymorphism

One class per State, each implementing a common interface whose methods are the Triggers. The Context delegates. Row-major storage: a class contains everything true about one State.

Its decisive advantage is **State-specific data and State-specific behavior in the same place**. The vending machine's `HasMoney` State carries an accumulated balance; `Dispensing` carries a selected product and a dispense deadline; `OutOfService` carries a fault code. With Java 21 sealed interfaces and records, each State can carry exactly its own fields and nothing else, and the compiler enforces exhaustive handling.

```java
public sealed interface VendingState {
    record Idle() implements VendingState {}
    record HasMoney(Money balance) implements VendingState {}
    record Dispensing(String productId, Money balance, Instant deadline) implements VendingState {}
    record OutOfService(String faultCode) implements VendingState {}
}
```

Its decisive cost is that **the machine as a whole is not a value**. There is no object you can print, diff, serialize, or hand to a test that says "here is the machine." Answering "can `Dispensing` reach `Cancelled`?" requires reading source. Rendering the state diagram requires bytecode analysis or a hand-maintained comment. This matters more than it sounds: for a 12-State workflow, the inability to *see* the machine is what causes the drift between the diagram in the wiki and the behavior in production.

The full pattern mechanics — interface shape, who performs the assignment, entry/exit hooks — belong to [Part V — State Pattern](../../part-5-design-patterns/01-state-pattern/README.md). Here it is one of three architectural options.

### Representation 2 — Transition Table: behavior as data

The machine is a collection of immutable `TransitionDefinition` records. Evaluation is a lookup keyed by `(fromStatus, triggerType)`.

```mermaid
flowchart LR
    T["Trigger(type=SELECT_PRODUCT)"] --> K["key = (HasMoney, SELECT_PRODUCT)"]
    S["Context.status = HasMoney"] --> K
    K --> M["Map lookup in transition table"]
    M -->|found| G["Evaluate Guard(s)"]
    M -->|absent| INV["NotDefined -> Invalid Transition"]
    G -->|true| P["Permitted(to=Dispensing, actions)"]
    G -->|false| R["GuardRejected"]
```

Because the machine is a value, five capabilities appear that the State pattern cannot offer without extra work:

1. **Inspectable.** `GET /admin/machines/trip` can return the entire legal-Transition set. Support engineers stop guessing.
2. **Testable as data.** A test asserts properties of the *whole* machine: every non-Terminal State has at least one outgoing Transition; every State is reachable from the initial State; no State except Terminal ones is a sink; every Terminal State has zero outgoing Transitions. These are graph assertions, and they catch a class of bug — an unreachable or inescapable State introduced by a merge — that no per-method unit test will find.
3. **Serializable.** The table renders directly to Mermaid, so the documentation diagram is generated, never stale.
4. **Diffable.** A pull request that changes the machine shows as added/removed rows, which is reviewable in a way that a 40-line `switch` edit is not.
5. **Introspectable at runtime for API purposes.** `permittedTriggers(status)` is a filter over the table — which is exactly what the HATEOAS-lite response in [API Design for Stateful Resources](../05-api-design-for-stateful-resources/README.md) needs.

Its cost is that State-specific *behavior* has nowhere natural to live. Guards and Actions become named references to functions held elsewhere, so the table tells you the shape of the machine but not what `NotifyRiderAction` does. For machines whose States carry substantially different data, the table degrades into a thin index over logic that lives somewhere else.

### Representation 3 — Framework: behavior as configuration

Spring Statemachine, XState, AWS Step Functions, Temporal, Camunda. These provide the table plus a large amount of machinery: hierarchical and parallel regions, forks and joins, entry/exit/do actions, deferred events, persistence of machine context, timers, visualization, and (in the workflow-engine cases) durable execution with automatic replay after a crash.

A framework earns its keep when you genuinely need three or more of the following, because each is expensive to build well:

- **Composite/Hierarchical States** with shared entry/exit semantics ([Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md)) — an ATM's `Authenticated` superstate wrapping `SelectingTransaction`, `EnteringAmount`, `Confirming`, all of which must exit to `Idle` on a card-removal Trigger.
- **Parallel regions** — a Trip whose payment sub-machine and ride sub-machine advance independently and must join before `Completed`.
- **Long-running durable orchestration** across services with compensation — which is a Saga, covered in [Saga as a Distributed State Machine](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md).
- **Non-engineers editing the machine.** Workflow products (approval routing, ticket lifecycles) sell configurability as a feature; then the machine *must* be data in a database, and a framework or a homegrown engine is mandatory.
- **Visual authoring/monitoring** as a product requirement, not a developer convenience.

The costs are real and routinely underestimated. A framework introduces its own lifecycle that must be reconciled with your persistence and transaction boundaries — Spring Statemachine's `StateMachinePersister` is an entire subsystem whose purpose is to bridge the framework's in-memory machine to your row. Debugging moves from your stack traces into framework internals. Version migration of a persisted machine definition becomes a first-class problem: what happens to the 40,000 Contexts sitting in a State that the new definition deleted? And the framework's concurrency model rarely matches the one you need, which is per-Context optimistic locking on a row ([Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)).

### The decision procedure

```mermaid
flowchart TD
    Q1{"Must non-engineers<br/>edit the machine at runtime?"}
    Q1 -->|yes| FW["Framework or DB-backed engine.<br/>Machine must be data."]
    Q1 -->|no| Q2{"Hierarchical or parallel regions,<br/>or cross-service compensation?"}
    Q2 -->|yes| FW
    Q2 -->|no| Q3{"Do States carry<br/>substantially different data?"}
    Q3 -->|yes| Q4{"More than ~8 States<br/>or need the machine inspectable?"}
    Q3 -->|no| TT["Transition Table"]
    Q4 -->|yes| HY["Hybrid: table for topology,<br/>sealed States for data + behavior"]
    Q4 -->|no| SP["State Pattern"]
```

The hybrid branch is where most mature backend systems land, and it deserves a name because it is a design, not a compromise: **the topology is data, the behavior is polymorphic.** A `Map<(Status, TriggerType), TransitionDefinition>` answers "is this move legal and what Guard applies"; a `sealed interface` hierarchy answers "what does this State hold and what does entering it do." Neither duplicates the other. The seed material's four problems distribute across these branches predictably: the traffic light is a pure table (three States, one Trigger, no data), the vending machine is a State pattern (four States, four Triggers, distinct per-State data), the ATM is hybrid trending framework (hierarchical `Authenticated` superstate), and the Trip is hybrid (flat States, distinct data, needs inspectability for the API).

## Model / Design

### The three representations side by side, for one Transition

| Aspect | State Pattern | Transition Table | Framework |
|---|---|---|---|
| Legality of a move | Implicit — the method either does something or throws | Explicit row; absence = Invalid Transition | Explicit config node |
| Where the Guard lives | Inside the State's Trigger method | `Guard` reference on the row | Config-declared guard bean/expression |
| Where per-State data lives | Fields of the State object | Nowhere — must live on the Context | Framework's extended state / variables |
| "Show me the machine" | Read the source | `List<TransitionDefinition>` | Built-in visualizer |
| Adding a State | New class; compiler flags exhaustive switches | New rows; no compile-time check that you added them | Config edit + migration of live instances |
| Adding a Trigger | New interface method; every State must implement | New rows only for States that accept it | Config edit |
| Cost of the 13th State | Linear, mechanical | Linear, trivial | Amortized to zero, but the framework tax is already paid |

Note the asymmetry in row 5 and 6, which is the crux. The State pattern gives compile-time safety when the *State set* grows and forces mechanical work when the *Trigger set* grows. The table gives cheap growth on both axes but no compile-time safety on either — which is why the table's graph-property tests are not optional garnish; they are the substitute for the compiler.

### Machine-level invariants a Transition Table lets you assert

```mermaid
flowchart LR
    subgraph checks["Graph assertions over the table"]
        C1["every State reachable from initial"]
        C2["every non-Terminal State has >= 1 outgoing"]
        C3["Terminal States have 0 outgoing"]
        C4["no duplicate (from, trigger) keys"]
        C5["every referenced Guard/Action bean exists"]
        C6["every State in the DB CHECK constraint<br/>appears in the table"]
    end
```

C6 is the one teams forget: the machine definition in code and the `CHECK (status IN (...))` constraint in the schema are two declarations of the same State set, and they drift. A startup assertion that compares them turns a future production write failure into a failed boot.

## Code

**Transition table, defined as data.** The key is a record; the definition is a record; the machine is a map.

```java
package com.handbook.statemachine.engine;

public record TransitionKey<S, T>(S from, T trigger) {}

public record TransitionDefinition<S, T>(
        S from, T trigger, S to,
        Guard guard,                 // Guard.ALWAYS when unconditional
        List<ActionSpec> actions,
        boolean idempotentReentry    // true if applying twice is a no-op success
) {}

public final class TableTransitionEngine<S extends Enum<S>, T extends Enum<T>>
        implements TransitionEngine<S> {

    private final Map<TransitionKey<S, T>, TransitionDefinition<S, T>> table;
    private final Set<S> terminalStates;

    public TableTransitionEngine(List<TransitionDefinition<S, T>> defs, Set<S> terminalStates) {
        this.table = defs.stream().collect(Collectors.toUnmodifiableMap(
                d -> new TransitionKey<>(d.from(), d.trigger()),
                Function.identity()));           // duplicate (from, trigger) fails fast here
        this.terminalStates = Set.copyOf(terminalStates);
    }

    @Override
    public TransitionResult<S> evaluate(StateSnapshot<S> snap, Trigger trigger, GuardFacts facts) {
        var def = table.get(new TransitionKey<>(snap.status(), (T) trigger.type()));
        if (def == null) return new TransitionResult.NotDefined<>(snap.status(), trigger.type());
        GuardResult g = def.guard().evaluate(snap, trigger, facts);
        return g.permitted()
                ? new TransitionResult.Permitted<>(def.from(), def.to(), trigger.type(), def.actions())
                : new TransitionResult.GuardRejected<>(def.from(), trigger.type(), g.guardName(), g.reason());
    }

    @Override
    public Set<TriggerType> permittedTriggers(S from) {
        return table.keySet().stream().filter(k -> k.from().equals(from))
                .map(k -> (TriggerType) k.trigger()).collect(Collectors.toSet());
    }
}
```

The Trip machine as a declared value — this is the artifact reviewers diff:

```java
@Configuration
class TripMachineConfig {

    @Bean
    TransitionEngine<TripStatus> tripEngine(Guards g) {
        var defs = List.of(
            def(REQUESTED,       ASSIGN_DRIVER, DRIVER_ASSIGNED, g.driverAvailable(), List.of(NOTIFY_RIDER)),
            def(REQUESTED,       CANCEL,        CANCELLED,       g.riderOwnsTrip(),   List.of(RELEASE_HOLD)),
            def(REQUESTED,       NO_DRIVER_TIMEOUT, EXPIRED,     Guard.ALWAYS,        List.of(NOTIFY_RIDER)),
            def(DRIVER_ASSIGNED, START_TRIP,    IN_PROGRESS,     g.driverNearPickup(),List.of(START_METER)),
            def(DRIVER_ASSIGNED, DRIVER_CANCEL, REQUESTED,       g.reassignBudgetLeft(), List.of(REMATCH)),
            def(DRIVER_ASSIGNED, CANCEL,        CANCELLED,       Guard.ALWAYS,        List.of(CHARGE_CANCEL_FEE)),
            def(IN_PROGRESS,     COMPLETE_TRIP, COMPLETED,       g.dropoffConfirmed(),List.of(PRICE_TRIP, CHARGE_RIDER))
        );
        return new TableTransitionEngine<>(defs, Set.of(COMPLETED, CANCELLED, EXPIRED));
    }
}
```

**Generating the diagram from the table** — why documentation stops drifting:

```java
static String toMermaid(List<TransitionDefinition<TripStatus, TripTrigger>> defs) {
    StringBuilder sb = new StringBuilder("stateDiagram-v2\n");
    for (var d : defs) {
        String guard = d.guard() == Guard.ALWAYS ? "" : " [" + d.guard().name() + "]";
        sb.append("    %s --> %s : %s%s%n".formatted(d.from(), d.to(), d.trigger(), guard));
    }
    return sb.toString();
}
```

**The hybrid.** The table owns topology; the sealed interface owns per-State data and entry behavior. The `status` enum is the join key between them.

```java
public sealed interface TripState {
    TripStatus status();                       // maps to the persisted status column

    record Requested(Instant requestedAt, LatLng pickup) implements TripState {
        public TripStatus status() { return REQUESTED; }
    }
    record DriverAssigned(UUID driverId, Instant assignedAt, int reassignCount) implements TripState {
        public TripStatus status() { return DRIVER_ASSIGNED; }
    }
    record InProgress(UUID driverId, Instant startedAt, String meterId) implements TripState {
        public TripStatus status() { return IN_PROGRESS; }
    }
    record Completed(Money fare, Instant endedAt) implements TripState {
        public TripStatus status() { return COMPLETED; }
    }
}

// Exhaustive over the sealed set: adding a State breaks the build here, by design.
static Duration slaFor(TripState s) {
    return switch (s) {
        case TripState.Requested r      -> Duration.ofMinutes(5);
        case TripState.DriverAssigned d -> Duration.ofMinutes(10);
        case TripState.InProgress p     -> Duration.ofHours(3);
        case TripState.Completed c      -> Duration.ZERO;
    };
}
```

## Database

Only the framework/configurable branch needs the machine in the database. When it does, the definition must be **versioned**, because live Contexts are mid-flight against the old definition.

```sql
CREATE TABLE machine_definition (
    id            UUID PRIMARY KEY,
    machine_name  VARCHAR(64) NOT NULL,
    definition_version INT     NOT NULL,
    published_at  TIMESTAMPTZ,
    CONSTRAINT machine_definition_unique UNIQUE (machine_name, definition_version)
);

CREATE TABLE machine_transition (
    id             UUID PRIMARY KEY,
    definition_id  UUID        NOT NULL REFERENCES machine_definition(id),
    from_status    VARCHAR(32) NOT NULL,
    trigger        VARCHAR(64) NOT NULL,
    to_status      VARCHAR(32) NOT NULL,
    guard_ref      VARCHAR(128),               -- name of a registered Guard bean
    action_refs    TEXT[]      NOT NULL DEFAULT '{}',
    CONSTRAINT machine_transition_unique UNIQUE (definition_id, from_status, trigger)
);

-- Each Context pins the definition version it started under.
ALTER TABLE trips ADD COLUMN definition_version INT NOT NULL DEFAULT 1;
```

`UNIQUE (definition_id, from_status, trigger)` is the deterministic-machine invariant expressed in DDL: one Transition per State per Trigger. Pinning `definition_version` on the Context is what makes a definition change safe — old Contexts keep running the machine they were created under, and the migration question becomes explicit instead of accidental.

## Tradeoffs

| Axis | State Pattern | Transition Table | Framework |
|---|---|---|---|
| Best fit | ≤ 8 States, rich per-State data, behavior-heavy | Any size, data-light States, topology-heavy | Hierarchical/parallel/durable/configurable |
| Machine visible as a value | No | Yes | Yes |
| Compile-time exhaustiveness | Yes (sealed + switch) | No — needs graph tests | No |
| Runtime reconfiguration | Impossible without deploy | Possible if table loaded from DB | Designed for it |
| Onboarding cost for a new engineer | Low | Low | High |
| Debugging depth | Your stack only | Your stack only | Framework internals |
| Live-instance migration on definition change | Deploy-time concern | Deploy-time concern, or versioned rows | First-class, unavoidable problem |
| Verdict | Use for device-like controllers | Default for backend lifecycles | Use only when 3+ framework-only features are needed |

Position, stated plainly: **default to the transition table for a backend lifecycle**, promote to the hybrid the moment States carry different data, and adopt a framework only when hierarchy, parallelism, durable cross-service orchestration, or runtime configurability is a stated requirement rather than an anticipated one. A homegrown table plus an outbox is roughly 300 lines and you will understand all of them at 3am; a framework is tens of thousands you will not.

## Interview Angle

- "Would you use Spring Statemachine here?" is usually a trap probing whether the candidate reaches for machinery before establishing the requirement. The right answer names the specific framework-only features that would justify it, and notes their absence in the stated problem.
- Candidates who propose the State pattern for a 20-State approval workflow have missed that the interesting property at that size is inspectability, not polymorphism.
- Ask how they'd answer "which Transitions are legal from `DRIVER_ASSIGNED`?" at runtime, for an API response. The table answers in one line; the State pattern requires adding a method to every State class.
- Ask what breaks when a new State is deployed while 40,000 Contexts are mid-flight. Strong candidates raise definition versioning and the DB `CHECK` constraint unprompted.
- The hybrid answer — topology as data, behavior as sealed types — is the senior-level answer, and it is more convincing when the candidate explains why neither representation alone suffices.

## Key Takeaways

- All three representations encode the same *States × Triggers* partial function; they differ in where it physically lives and therefore in what becomes cheap.
- The State pattern's advantage is per-State data plus compiler-enforced exhaustiveness; its cost is that the machine is not a value you can print, diff, or test as a graph.
- The Transition Table's advantage is that the machine *is* data — inspectable, serializable to a diagram, diffable in review, and testable with graph-level invariants that substitute for the compiler.
- A framework is justified by hierarchical or parallel regions, durable cross-service orchestration, or runtime configurability by non-engineers — not by machine size alone.
- The hybrid (table for topology, sealed interface for per-State data and behavior) is where most mature backend lifecycles land.
- If the machine lives in the database, it must be versioned and each Context must pin the version it started under.
