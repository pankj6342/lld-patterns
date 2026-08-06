# State

> Three ways to represent a State in code — enum, State-pattern class, sealed interface — and the rule for choosing between them.

**Depends on:** [Context](../02-context/README.md), [Part I — State Models](../../part-1-foundations/04-state-models/README.md), [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md)
**Used by:** [Transition](../04-transition/README.md), [Terminal State](../08-terminal-state/README.md), [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md), [Part V — State Pattern](../../part-5-design-patterns/01-state-pattern/README.md)

## Core Idea

A State is one discrete, named condition that *fully determines* what the Context may do next. "Fully determines" is the load-bearing phrase: if two Contexts occupy the same State but permit different Triggers, then the State is under-specified and at least one more State is hiding inside it. Representing States explicitly — as a closed set the compiler knows about — is what converts "what can happen now?" from a code-reading exercise into a lookup.

## Concept

### The test for whether something is a State

Take any two Contexts in the same candidate State. If the set of Triggers each will accept is identical, the State is well-formed. If not, the State is really two States wearing one name.

Apply this to a `Trip` in `DRIVER_ASSIGNED`. Some assigned Trips are waiting for the driver to arrive; others have a driver who has arrived and is waiting for the rider. Can both accept `startTrip`? If the Guard for `startTrip` is "driver is at pickup," then no — the two are behaviourally different, and the honest model splits `DRIVER_ASSIGNED` into `DRIVER_EN_ROUTE` and `DRIVER_ARRIVED`. Whether that split is worth making is a design judgment (more States means more Transitions to enumerate); *recognising* that the split exists is not optional, because the alternative is a Guard silently doing the work of a State.

The inverse error is over-splitting: creating `PAYMENT_PENDING_RETRY_1`, `PAYMENT_PENDING_RETRY_2`, `PAYMENT_PENDING_RETRY_3`. Retry count is data, not State — all three accept the same Triggers and behave identically. The rule: **if the difference is a number and behaviour is identical, it is a field; if the difference is which Triggers are accepted, it is a State.**

### Boolean flag soup

The most common real-world alternative to explicit State is a set of independent booleans:

```java
// Every combination is representable. Almost none is valid.
boolean isPaid;
boolean isShipped;
boolean isCancelled;
boolean isRefunded;
```

Four booleans encode sixteen combinations. The Order lifecycle has perhaps six legal conditions. The other ten — shipped but not paid, cancelled and shipped, refunded but never paid — are representable, unreachable by design, and reachable by bug. Nothing in the type system or the schema says which is which, so every reader of the code must reconstruct the legal set from memory, and every writer must remember to update two flags atomically.

```mermaid
flowchart TD
    B["4 independent booleans<br/>= 16 representable combinations"]
    B --> L["6 legal"]
    B --> I["10 illegal but representable"]
    I --> BUG["Each is a latent bug with<br/>no compile-time or schema defence"]
    E["1 status enum with 6 values<br/>= 6 representable combinations"]
    E --> OK["Illegal combinations are<br/>unrepresentable, not merely unwanted"]
```

Flag soup is seductive because each flag arrives individually, in a different sprint, each justified locally. The diagnostic question when reviewing such a model: *can two of these booleans be true at once, and if not, why are they two booleans?* The refactor is mechanical — replace the flags with one `status` enum, and keep only those booleans that are genuinely orthogonal to the lifecycle (`isPriority`, `isTestOrder`).

An important nuance: some flags *are* orthogonal and should stay. A Trip can be `IN_PROGRESS` and `isPooled`, and pooling does not change which Triggers are accepted. Orthogonal dimensions that *do* change accepted Triggers are a different thing — genuine parallel regions, discussed in [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md).

### Three representations

**Enum.** `enum TripStatus { REQUESTED, DRIVER_ASSIGNED, IN_PROGRESS, COMPLETED, CANCELLED }`. States are names; behaviour lives in a Transition table or a switch. Cheapest to persist, trivially serialisable, exhaustively switchable. This is the correct default for the vast majority of business lifecycles.

**State-pattern class.** One class per State implementing a common interface, each holding its own behaviour. The Gang of Four shape from the vending machine seed problem. Behaviour is co-located with the State that owns it, so adding a State is one new file rather than *N* edited switches. Costs: the State object must be mapped back to a persisted `status` value, and the class-per-State proliferation is real overhead for a five-State machine with two Triggers.

**Sealed interface (Java 21).** A closed hierarchy of records, one per State, each carrying *its own* data. This is the representation to reach for when different States genuinely hold different fields — the arrangement that eliminates the "nullable column soup" the Context chapter warned about, because `Dispensing` can require a `productId` in its constructor while `Idle` has no fields at all. Combined with exhaustive `switch` expressions, the compiler enforces that every State is handled.

| Representation | State-specific data | Behaviour location | Persistence | Best for |
|---|---|---|---|---|
| Enum | Nullable fields on Context | Transition table / switch | `status` VARCHAR directly | Flat business lifecycles, 3–12 States |
| State-pattern class | Fields on the State object (transient) | In the State class | Name → class registry | Rich per-State behaviour, device controllers |
| Sealed interface + records | Typed fields per State, non-null | Exhaustive switch or per-record methods | Discriminated JSONB + `status` | Heterogeneous State data, compile-time exhaustiveness |

### How much data should a State carry?

As little as possible, and specifically: only data that is *meaningless outside that State*.

`balanceCents` on a vending machine is meaningful in `HasMoney` and `Dispensing`, zero in `Idle`. That is State-scoped. `locationCode` is meaningful always — that belongs on the Context. `fareCents` on a Trip is meaningful only from `COMPLETED` onward, which makes it State-scoped in principle, but because it must be queried, reported on, and summed, it lives as a Context column with a `CHECK` tying it to Status. This tension — State-scoped semantics versus queryability — is the real driver of the representation choice, more than elegance is.

The hard rule that survives all three representations: **State-scoped data must be cleared on exit.** A `selectedProductId` left behind after returning to `Idle` is how a machine dispenses the previous customer's product. Exit Actions exist for this (see [Action](../07-action/README.md)); with sealed records it is free, because leaving `Dispensing` discards the `Dispensing` instance entirely.

### State versus Status

Per the terminology table these are different words. A State is internal and behavioural; a Status is what is shown or reported. They are frequently 1:1, and when they are, the distinction is invisible and harmless. They diverge in two situations worth naming.

*Collapsing:* a ride-hailing app shows the rider "Driver on the way" for both `DRIVER_EN_ROUTE` and `DRIVER_ARRIVED`, because the rider's UI does not need the distinction. Two States, one Status.

*Splitting:* an Order in internal State `CANCELLED` is shown as "Cancelled" to the customer but as "Cancelled — refund pending" or "Cancelled — refunded" in the support console, derived from the refund aggregate. One State, several Statuses.

The mapping is a presentation concern and belongs in a view/DTO layer, never in the machine. Adding a State because marketing wants a different label is how a five-State machine becomes a fifteen-State machine.

```mermaid
stateDiagram-v2
    state "Driver on the way (Status)" as OnWay {
        DriverEnRoute --> DriverArrived : driverAtPickup [withinGeofence]
    }
    [*] --> Requested : requestTrip
    Requested --> OnWay : assignDriver [driverAvailable]
    OnWay --> InProgress : startTrip [riderOnboard]
    InProgress --> Completed : completeTrip [atDropoff]
    Requested --> Cancelled : cancel
    OnWay --> Cancelled : cancel [beforePickup]
    Completed --> [*]
    Cancelled --> [*]
```

Both internal States sit inside one customer-visible Status. Grouping them this way also previews the composite-State machinery of [Chapter 11](../11-composite-and-hierarchical-state/README.md): `cancel` is accepted from either child, so it is declared once on the parent.

## Model / Design

### Fields of a State (as a definition, not a row)

| Field | Type | Notes |
|---|---|---|
| `name` | String / enum constant | The persisted `status` value; stable forever once released |
| `terminal` | boolean | No outgoing Transitions; see [Terminal State](../08-terminal-state/README.md) |
| `permittedTriggers` | Set of TriggerType | Derived from the Transition definitions, not declared twice |
| `onEntry` | Action list | Runs after the Context has moved into this State |
| `onExit` | Action list | Runs before the Context leaves; clears State-scoped data |
| `parent` | State (optional) | Non-null for children of a Composite State |
| `stateData` shape | Type / schema | Typed per-State fields (sealed records) or a JSONB shape |

A State has no `id` and no row of its own. It is identified by name, and the name is a published contract: once `IN_PROGRESS` has been written to a million rows and an audit archive, renaming it is a data migration plus a consumer-compatibility problem. Choose State names once, in the domain's language, and treat them as immutable API.

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [Context](../02-context/README.md) | 1 Context occupies 1 State | The `status` column |
| [Transition](../04-transition/README.md) | 0..* outgoing, 0..* incoming | A State with zero outgoing is Terminal; zero incoming and not initial is unreachable — a modelling bug |
| [Action](../07-action/README.md) | 0..* entry, 0..* exit | Owned by the State, not by the Transition |
| Parent State | 0..1 | Composite nesting |

### Common mistakes

**Flag soup instead of a State**, as above — the dominant one.

**A `PENDING` or `PROCESSING` State that means "some other system is working."** These are legitimate, but they must have a timeout Transition, or Contexts accumulate there forever. Any State whose exit depends on an external party needs a timer ([Chapter 10](../10-timeout-and-timer-driven-transitions/README.md)).

**An `ERROR` State that everything can reach and nothing can leave.** This is a Terminal State pretending to be a recovery mechanism. If an operator can retry, the State has an outgoing Transition and is not terminal; if not, name it `FAILED` and mean it.

**States that encode a count or a timestamp** — `RETRY_1`, `WAITING_5_MIN`. Data, not State.

**Reusing one State for two meanings** — an `INACTIVE` that means both "not yet activated" and "deactivated after use." These accept different Triggers (`activate` versus nothing) and must be separate.

**Unreachable States.** A State with no incoming Transition is dead code that will nonetheless appear in every switch statement and every UI dropdown forever. Enumerating incoming Transitions per State, once, catches these.

## Code

Flat enum — the default:

```java
package com.handbook.statemachine.domain.trip;

public enum TripStatus {
    REQUESTED,
    DRIVER_ASSIGNED,
    IN_PROGRESS,
    COMPLETED(true),
    CANCELLED(true);

    private final boolean terminal;

    TripStatus() { this(false); }
    TripStatus(boolean terminal) { this.terminal = terminal; }

    public boolean isTerminal() { return terminal; }
}
```

Sealed interface — when States carry different data. This is the representation that makes illegal field combinations unrepresentable rather than merely constrained:

```java
package com.handbook.statemachine.domain.vending;

public sealed interface VendingState
        permits Idle, HasMoney, Dispensing, OutOfService {

    String statusName();   // the value persisted in the status column
}

public record Idle() implements VendingState {
    public String statusName() { return "IDLE"; }
}

public record HasMoney(int balanceCents) implements VendingState {
    public HasMoney {
        if (balanceCents <= 0) throw new IllegalArgumentException("HasMoney requires a balance");
    }
    public String statusName() { return "HAS_MONEY"; }
}

public record Dispensing(UUID productId, int balanceCents, int priceCents) implements VendingState {
    public int changeDueCents() { return balanceCents - priceCents; }
    public String statusName() { return "DISPENSING"; }
}

public record OutOfService(String faultCode, Instant since) implements VendingState {
    public String statusName() { return "OUT_OF_SERVICE"; }
}
```

`Idle` has no balance field, so a machine in `Idle` cannot be holding money — not by constraint, but by construction. `Dispensing` requires a product and a price, so it cannot exist without a selection. The nullable-column problem is gone because the fields do not exist in the wrong States.

Exhaustive dispatch, with no `default` branch:

```java
static Set<TriggerType> permittedTriggers(VendingState state) {
    return switch (state) {
        case Idle ignored           -> Set.of(TriggerType.INSERT_MONEY, TriggerType.MAINTENANCE_MODE);
        case HasMoney ignored       -> Set.of(TriggerType.INSERT_MONEY, TriggerType.SELECT_PRODUCT,
                                              TriggerType.CANCEL);
        case Dispensing ignored     -> Set.of(TriggerType.DISPENSE_COMPLETE, TriggerType.DISPENSER_FAULT);
        case OutOfService ignored   -> Set.of(TriggerType.SERVICE_COMPLETE);
    };
}
```

Adding a fifth State to the `permits` clause breaks this method's compilation. That is the entire value proposition: the set of States is closed, and every place that must handle all of them is found by the compiler rather than by an incident.

Rehydrating a sealed State from a row — the one real cost of this representation:

```java
static VendingState fromRow(String status, JsonNode stateData) {
    return switch (status) {
        case "IDLE"          -> new Idle();
        case "HAS_MONEY"     -> new HasMoney(stateData.get("balanceCents").asInt());
        case "DISPENSING"    -> new Dispensing(
                                    UUID.fromString(stateData.get("productId").asText()),
                                    stateData.get("balanceCents").asInt(),
                                    stateData.get("priceCents").asInt());
        case "OUT_OF_SERVICE"-> new OutOfService(stateData.get("faultCode").asText(),
                                    Instant.parse(stateData.get("since").asText()));
        default -> throw new IllegalStateException("Unknown persisted status: " + status);
    };
}
```

This mapper is the seam where an unknown `status` value must fail loudly — a row written by a newer deployment and read by an older one is a real event during rolling upgrades, and silently defaulting it to `Idle` would release someone's money.

## Database

```sql
CREATE TABLE vending_machines (
    id            UUID PRIMARY KEY,
    status        VARCHAR(24) NOT NULL,
    state_data    JSONB       NOT NULL DEFAULT '{}'::jsonb,
    version       BIGINT      NOT NULL DEFAULT 0,
    -- ... timestamps as in Chapter 2

    CONSTRAINT vm_status_valid CHECK (status IN
        ('IDLE','HAS_MONEY','DISPENSING','OUT_OF_SERVICE')),

    -- The sealed-record invariants, restated at the storage layer.
    CONSTRAINT vm_state_data_shape CHECK (
        CASE status
            WHEN 'IDLE'       THEN state_data = '{}'::jsonb
            WHEN 'HAS_MONEY'  THEN (state_data->>'balanceCents')::int > 0
            WHEN 'DISPENSING' THEN state_data ? 'productId' AND state_data ? 'priceCents'
            WHEN 'OUT_OF_SERVICE' THEN state_data ? 'faultCode'
        END)
);

CREATE INDEX idx_vm_status ON vending_machines (status);
```

A reference table for States is worth having *only* for the operational metadata a UI or a report needs — display labels, ordering, terminality — and never as a foreign key the machine consults at runtime:

```sql
CREATE TABLE state_definitions (
    machine_type  VARCHAR(48) NOT NULL,
    status        VARCHAR(32) NOT NULL,
    display_label VARCHAR(64) NOT NULL,
    is_terminal   BOOLEAN     NOT NULL DEFAULT false,
    sort_order    SMALLINT    NOT NULL,
    PRIMARY KEY (machine_type, status)
);
```

Deliberately *not* a foreign key from `vending_machines.status`. Making it one means a bad row in a metadata table can block every Transition in production, and it tempts the next engineer into thinking States can be added by INSERT. States are added by deploy.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Representation | Enum | Sealed interface of records | Enum unless States carry different data; then sealed |
| Behaviour location | Switch on enum | Method on State class | Switch for ≤3 Triggers; State classes when per-State behaviour is substantial |
| State-scoped data | Nullable Context columns | `state_data JSONB` + shape CHECK | JSONB beyond ~3 State-specific fields; typed columns for anything queried or aggregated |
| Status column type | `VARCHAR` + `CHECK` | Postgres `ENUM` | VARCHAR + CHECK — PG enum values cannot be removed and migrations are one-way |
| State metadata | Hardcoded | `state_definitions` table for labels only | Table for display metadata, never as an FK or a runtime rule source |
| Splitting a State | Add a State | Add a Guard on the existing one | Split when accepted Triggers differ; Guard when only the outcome differs |
| Number of States | Few, with rich data | Many, each simple | Few — every added State multiplies the Transition matrix to enumerate and test |

## Interview Angle

- Boolean flags in a proposed schema are the single highest-yield thing to attack. Ask "can `isShipped` and `isCancelled` both be true?" and let the candidate discover the sixteen-combination problem.
- "Should retry count be a State?" is a clean discriminator. The right answer distinguishes behavioural difference from data difference in one sentence.
- Asking for the enum-versus-State-class choice tests whether the candidate has a *rule* or a *preference*. A rule ("States carrying different data get a sealed hierarchy; otherwise an enum") beats an aesthetic argument.
- A candidate who names the State/Status distinction unprompted — "the rider sees one label for two internal States" — is showing they have shipped a customer-facing lifecycle.
- Probe for the reverse-mapping problem: "your State objects have constructor arguments; how do you load one from a database row?" Many candidates design the sealed hierarchy and never think about rehydration or rolling deploys.

## Key Takeaways

- A State is well-formed only if every Context in it accepts the same set of Triggers; if not, split it.
- Differences that are numeric or informational are data. Differences that change accepted Triggers are States.
- Boolean flag soup makes illegal combinations representable; one `status` enum makes them unrepresentable.
- Enum is the default representation; a Java 21 sealed interface of records is the answer when States carry genuinely different, non-null data.
- State-scoped data must be cleared on exit — automatic with sealed records, an explicit exit Action otherwise.
- State names are permanent API. `state_definitions` may hold display metadata but must never be a runtime rule source or a foreign key.
- Next: [Transition](../04-transition/README.md) turns the State set into a machine by defining the legal moves between them.
