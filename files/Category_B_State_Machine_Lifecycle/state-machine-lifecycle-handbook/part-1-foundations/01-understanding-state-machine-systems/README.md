# Understanding State-Machine Systems

> What makes a system "state-machine shaped", and why an `if/else` ladder on a status field is already a state machine — just an undocumented one.

**Depends on:** none (starting point)
**Used by:** every later chapter

## Core Idea

A system is state-machine shaped when the answer to "what is this object allowed to do right now?" depends entirely on a **discrete, named condition the object currently occupies**, and not on its data. A vending machine with ₹50 inserted and a vending machine with ₹50 inserted *while dispensing* hold the same balance and reject completely different requests. The balance is data; the difference in permitted behavior comes from something else, and that something else is State.

Every such system — vending machine, traffic light, ATM, ride-hailing trip, e-commerce order, subscription, TCP connection — answers the same four questions: what are the States, what Triggers movement between them, what must hold true for that movement to be allowed, and what happens as a consequence. The rest of this handbook is those four questions, taken seriously.

## Concept

### Behavior conditioned on condition, not on data

Ordinary business logic branches on data: if the cart total exceeds a threshold, apply free shipping. State-machine logic branches on *phase of life*: a `Trip` that has not yet been assigned a driver cannot be started, no matter what its fare estimate, pickup coordinates, or rider tier say. The permission is not a function of the object's attributes; it is a function of where the object is in its own lifecycle.

The diagnostic question is therefore not "does this object have a status field?" — almost everything does — but: **does the set of operations this object accepts change as it moves through its life, and does it change discontinuously?** Discontinuity matters. A discount that scales smoothly with order value is data-driven logic. A refund that is allowed before shipment and forbidden after it is a State boundary: the same request flips from legal to illegal at a single named instant.

```mermaid
stateDiagram-v2
    [*] --> Idle : powerOn
    Idle --> HasMoney : insertMoney [amount > 0]
    HasMoney --> HasMoney : insertMoney
    HasMoney --> Dispensing : selectProduct [inStock and balance >= price]
    HasMoney --> Idle : cancel
    Dispensing --> Idle : dispenseComplete
    Dispensing --> Faulted : motorTimeout
    Faulted --> Idle : serviceReset
```

Read the diagram as a permission table, not as a flowchart. `selectProduct` exists exactly once, on exactly one edge — which means it is legal from exactly one State. `cancel` is legal from `HasMoney` and nowhere else, which is a design decision with real consequences: it says cash cannot be reclaimed once dispensing has begun. That decision is invisible in a schema and invisible in a list of API endpoints. It is only visible in the edge set.

### The four questions

```mermaid
flowchart LR
    Q1["1. What are the States?"] --> Q2["2. What Triggers movement?"]
    Q2 --> Q3["3. What must hold true<br/>to permit the move?"]
    Q3 --> Q4["4. What happens as<br/>a consequence?"]
```

1. **What are the States?** The finite, named set of conditions the object can occupy, exactly one at a time. Formalized in [State Models](../04-state-models/README.md).
2. **What Triggers movement?** A command from a user, an event from another system, or a timer firing. Formalized in [Triggers vs Actions vs Side Effects](../07-triggers-vs-actions-vs-side-effects/README.md).
3. **What must hold true?** The Guard — the boolean precondition that decides whether a requested move is permitted. Formalized in [Guards and Invariants](../06-guards-and-invariants/README.md).
4. **What happens as a consequence?** The Action — cash dispensed, email sent, counter incremented, timer armed. Also [Triggers vs Actions vs Side Effects](../07-triggers-vs-actions-vs-side-effects/README.md).

These four questions decompose into the causal chain that structures the whole book, given in [ARCHITECTURE.md](../../ARCHITECTURE.md): State → Transition → Guard → Trigger/Event → Action → Invalid Transition → Persistence & Recovery. A design that cannot answer all four is not incomplete in a cosmetic way; it is missing information the implementation will have to invent, and it will invent it inconsistently in each call site.

Applied across domains, the four questions expose how little actually differs:

| | States | Trigger kind | Representative Guard | Representative Action |
|---|---|---|---|---|
| Vending machine | Idle, HasMoney, Dispensing, Faulted | User command | `balance >= price and inStock` | Release product, return change |
| Traffic light | Red, Green, Yellow | Timer | `elapsed >= phaseDuration` | Switch lamp, notify pedestrian signal |
| ATM | Idle, CardInserted, Authenticated, Dispensing | User command | `pinAttempts < 3`, `machineHasCash` | Debit account, dispense notes, eject card |
| Trip | Requested, DriverAssigned, InProgress, Completed, Cancelled | External event | `state == InProgress` before completion | Compute fare, charge rider, notify driver |
| Subscription | Trialing, Active, PastDue, Cancelled | Timer + event | `invoiceUnpaid and graceExpired` | Revoke entitlements, send dunning email |

The nouns are unrelated. The structure is identical. That is the entire premise of this handbook.

### The `if/else` ladder is a state machine in disguise

Most production systems already contain state machines; they just contain them accidentally. The characteristic shape is a service method that begins by interrogating a status field:

```java
public void completeTrip(UUID tripId) {
    Trip trip = repository.findById(tripId).orElseThrow();
    if (trip.getStatus() == Status.IN_PROGRESS) {
        trip.setFare(pricing.calculate(trip));
        trip.setStatus(Status.COMPLETED);
        repository.save(trip);
        notifier.emailReceipt(trip);
    } else if (trip.getStatus() == Status.COMPLETED) {
        // already done; do nothing
    } else if (trip.getStatus() == Status.CANCELLED) {
        throw new IllegalStateException("cancelled");
    }
    // REQUESTED and DRIVER_ASSIGNED fall through silently
}
```

This is a state machine. It has States (`Status`), a Trigger (`completeTrip`), a Guard (`status == IN_PROGRESS`), and an Action (fare calculation plus a receipt email). Nothing about the underlying model is wrong. What is wrong is that the model exists only as an emergent property of scattered conditionals, and that has six concrete consequences:

**The legal edge set is not enumerable.** No artifact in the codebase answers "from `DriverAssigned`, what can happen?" Answering it requires grepping every service method for every status comparison and mentally reassembling the graph. The graph exists; it is just not written down anywhere, which means no two engineers hold the same version of it.

**Guards and input validation are conflated.** In the snippet above, `status == IN_PROGRESS` (a lifecycle Guard) will sit beside `tripId != null` and `fare >= 0` (input validation) in the same conditional block, and the two get maintained as if they were the same kind of rule. They are not: one concerns whether the request is well-formed, the other concerns whether the object is in a phase where the request means anything. [Guards and Invariants](../06-guards-and-invariants/README.md) separates them properly.

**Unhandled origin States fail silently.** The `REQUESTED` and `DRIVER_ASSIGNED` branches fall off the end of the ladder and return normally. The caller receives HTTP 200. Nothing happened. This is the single most expensive failure mode in lifecycle systems, because it produces no error, no log line, and no alert — only a support ticket three weeks later. An Invalid Transition must be rejected with a typed error, never dropped; the book returns to this repeatedly.

**Adding a State is an O(N) edit across call sites.** Introduce `DRIVER_ARRIVED` between `DriverAssigned` and `InProgress`, and every ladder that compares against `DRIVER_ASSIGNED` must be revisited. There is no compiler assistance, because a status enum comparison that no longer matches simply evaluates to `false`. The system degrades toward "requests that quietly do nothing".

**Nothing records that a Transition happened.** `setStatus(COMPLETED)` overwrites the previous value. The prior State, the moment of change, the actor who caused it, and the reason are all destroyed. When a rider disputes a fare, the only available answer is the current status — not the sequence that produced it. A [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) is not an add-on feature; it is the natural output of modelling Transitions as objects rather than as assignments.

**Concurrency has nowhere to attach.** Two `completeTrip` calls arriving simultaneously both read `IN_PROGRESS`, both pass the check, both compute a fare, and both email a receipt. The check-then-act window is wide open, and there is no single point at which to place a version check or a lock, because the "transition" is not a thing — it is a read, some mutation, and a write, spread across a method body. Part IV builds the fix on top of a first-class Transition, which is why [Transition Models](../05-transition-models/README.md) has to come first.

### Where the difficulty actually lives

Beginners model the States. The States are the easy part — usually a handful of obvious nouns that a domain expert can list in two minutes. The difficulty is in the edges, and specifically in three properties of the edge set:

| Property | Why it is hard |
|---|---|
| **Sparseness** | With *n* States there are *n²* conceivable ordered pairs but typically only ~2*n* legal Transitions. The design work is justifying every absence, not every presence. "Why can `Cancelled` not become `InProgress`?" is a requirements question with a real answer. |
| **Asymmetry** | Legal moves are rarely reversible. `Shipped → Delivered` exists; `Delivered → Shipped` does not. Undo is a *new* forward Transition (a return, a chargeback), never a rewind. |
| **Externally visible consequences** | Once cash leaves the hopper or a receipt email is sent, no database rollback undoes it. A Transition that fires an external Action cannot be treated as a transaction that either fully happened or fully did not. |

The third property is what separates lifecycle engineering from ordinary CRUD engineering, and it is the reason Part IV exists. A failed `UPDATE` is recoverable. A failed `UPDATE` that already dispensed ₹2000 in cash is an incident.

### Not every stateful object is a state machine

An object with a status column used purely for reporting — a support ticket tagged `open`/`closed` with no rule about who may change it, when, or with what consequence — is a CRUD entity with a categorical attribute. Reaching for the State pattern there adds indirection and buys nothing. [Domain Boundaries](../08-domain-boundaries/README.md) draws that line precisely; the short version is that a state machine is warranted when Transitions are *guarded* and *consequential*, and not merely when a field happens to hold one of several values.

## Model / Design

The minimal vocabulary, in the order the rest of the book uses it:

```mermaid
flowchart TD
    C["Context<br/>(Trip, ATM, VendingMachine)"] -->|holds exactly one| S["current State"]
    T["Trigger<br/>(command, event, timer)"] -->|requests| TR["Transition<br/>source → target"]
    TR -->|permitted only if| G["Guard evaluates true"]
    G -->|true| A["Action fires"]
    G -->|false| IT["Invalid Transition<br/>typed rejection"]
    A -->|assigns new| S
    TR -->|appended to| L["Transition Log"]
```

The **Context** is the object whose lifecycle is being modelled — named after the domain noun (`Trip`, `ATM`, `VendingMachine`), never literally `Context` in code. It holds exactly one current State at any instant. That "exactly one" is a hard invariant: a Context that is simultaneously `Cancelled` and `InProgress` is corrupt, and any model that allows the combination (typically by using several independent boolean flags) has lost the guarantee before a single line of business logic is written. [Classification Framework](../03-classification-framework/README.md) treats that failure mode as a first-class anti-pattern.

Concretely, the transformation this book asks for is from the ladder above to something that names its parts:

| Ladder version | State-machine version |
|---|---|
| `if (status == IN_PROGRESS)` scattered per method | One declared Transition `InProgress --(completeTrip)--> Completed` |
| Missing branch → silent no-op | Unmatched Trigger → `InvalidTransitionException` |
| `setStatus(...)` | Transition applied, `version` incremented, log row appended |
| Guard mixed with validation | Guard as a named, testable, reusable predicate |
| Side effect inline, mid-method | Action bound to the Transition or to State entry |

## Code

The same operation, expressed so the machine is visible rather than implied. This is a sketch — [Transition Models](../05-transition-models/README.md) develops it properly and Part II turns it into a domain model.

```java
package com.handbook.statemachine.foundations;

public enum TripStatus { REQUESTED, DRIVER_ASSIGNED, IN_PROGRESS, COMPLETED, CANCELLED }

public enum TripTrigger { ASSIGN_DRIVER, START_TRIP, COMPLETE_TRIP, CANCEL }
```

```java
/** The legal edge set as data, in one place, readable in ten seconds. */
private static final Map<TripStatus, Map<TripTrigger, TripStatus>> EDGES = Map.of(
    TripStatus.REQUESTED, Map.of(
        TripTrigger.ASSIGN_DRIVER, TripStatus.DRIVER_ASSIGNED,
        TripTrigger.CANCEL,        TripStatus.CANCELLED),
    TripStatus.DRIVER_ASSIGNED, Map.of(
        TripTrigger.START_TRIP, TripStatus.IN_PROGRESS,
        TripTrigger.CANCEL,     TripStatus.CANCELLED),
    TripStatus.IN_PROGRESS, Map.of(
        TripTrigger.COMPLETE_TRIP, TripStatus.COMPLETED),
    TripStatus.COMPLETED, Map.of(),   // Terminal State: no outgoing edges
    TripStatus.CANCELLED, Map.of()    // Terminal State
);

public TripStatus resolve(TripStatus from, TripTrigger trigger) {
    TripStatus to = EDGES.getOrDefault(from, Map.of()).get(trigger);
    if (to == null) {
        throw new InvalidTransitionException(from, trigger);
    }
    return to;
}
```

Three things changed and all three matter. The graph became a queryable artifact rather than an emergent property of control flow. The absence of an edge became an explicit typed rejection rather than a fall-through. And Terminal States became visibly terminal — `Map.of()` states, in one glance, that nothing follows `COMPLETED`, a fact the ladder version could only express by the absence of code.

What this sketch still lacks: Guards more expressive than "the edge exists", Actions attached to Transitions, a durable log, and any concurrency control. Those are Chapters 5 through 7 and Part IV respectively.

## Database

Even at this stage one schema decision is worth fixing, because it propagates everywhere. The persisted current condition is a `status` column — never `state`, both to avoid reserved-word friction across SQL dialects and to preserve the book's distinction: the column stores the persisted **Status** label, while the in-memory **State** may be a richer object carrying behavior and data.

```sql
CREATE TABLE trips (
    id          UUID        PRIMARY KEY,
    rider_id    UUID        NOT NULL,
    driver_id   UUID,
    status      VARCHAR(32) NOT NULL,
    fare_minor  BIGINT,
    version     BIGINT      NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT trips_status_valid CHECK (status IN
        ('REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS','COMPLETED','CANCELLED')),
    -- A driver must exist for every State at or beyond assignment.
    CONSTRAINT trips_driver_required CHECK (
        status = 'REQUESTED' OR status = 'CANCELLED' OR driver_id IS NOT NULL),
    -- Fare exists only once the trip has completed.
    CONSTRAINT trips_fare_only_when_complete CHECK (
        (status = 'COMPLETED') = (fare_minor IS NOT NULL))
);

CREATE INDEX idx_trips_status_updated ON trips (status, updated_at DESC);
```

The two `CHECK` constraints beyond the enumeration are the interesting ones: they encode *State-dependent field presence*. `fare_minor` is meaningless before completion and mandatory after it, and expressing that in the schema means a bug in the application layer surfaces as a constraint violation rather than as a silently null fare. The `version` column is unused so far and exists deliberately; [Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) explains why a lifecycle table without it is a race condition waiting for traffic.

## Tradeoffs

| Decision | Implicit conditionals on a status field | Explicit state machine |
|---|---|---|
| Cost to build the first two States | Near zero | A modelling step up front |
| Cost to add the fifth State | Touches every call site, no compiler help | One edge added in one place |
| Legal moves discoverable | No — must be reconstructed by reading code | Yes — the edge set is an artifact |
| Unhandled Trigger | Silent no-op, HTTP 200 | Typed rejection |
| History available | No, overwritten by the last write | Natural byproduct of modelled Transitions |
| Attach concurrency control | Nowhere obvious | One choke point per Transition |
| Right choice when | ≤ 3 States, no Guards beyond origin check, no external Actions, no audit need | Anything else |

The honest position: the ladder is not always wrong. A two-State toggle with no consequences does not need a machine. The ladder becomes wrong at the point where a reader of the code can no longer answer "what can happen next?" without grepping — which in practice is around four States or the first guarded Transition with an external Action, whichever comes first. Past that point the ladder does not stay simple; it accumulates the same logic the machine would have had, minus the structure.

## Interview Angle

- The signal an interviewer is looking for in "design a vending machine" is whether the candidate opens by enumerating States and legal Transitions, or by writing `insertMoney()` and `dispense()` as unconditional methods on one class. The second path produces a design where every method must defensively re-derive what phase the machine is in.
- Saying "I'd use a status enum and check it in each method" is a correct but junior answer. The follow-up is always some version of "now add a fifth state and an audit requirement", and the ladder answer has no good response.
- Volunteering what happens on an **Invalid Transition** — before being asked — is one of the cheapest strong signals available. Most candidates model only the happy path and treat illegal Triggers as impossible; production systems receive them constantly, from duplicate webhooks, retried mobile requests, and out-of-order events.
- Expect the domain noun to be swapped mid-interview ("same thing, but it's an elevator"). The point is to test whether the model was domain-specific or abstraction-based. A design that collapses when the noun changes was coupled to vocabulary rather than structure.
- Naming that fare/receipt emission is an externally visible Action, and therefore needs idempotency, distinguishes candidates who have operated such a system from those who have only drawn one.

## Key Takeaways

- A system is state-machine shaped when permitted behavior changes discontinuously with lifecycle phase, not with data values.
- Every such system answers four questions: what States exist, what Triggers movement, what Guard must hold, what Action follows.
- An `if/else` ladder on a status field *is* a state machine — one whose edge set is unwritten, whose unhandled cases fail silently, and which has no place to record history or attach concurrency control.
- The hard part is the edges, not the States: they are sparse, asymmetric, and frequently carry irreversible external consequences.
- Exactly one State at a time is a hard invariant; representations that permit two simultaneously are broken before any logic is written.
- The persisted column is `status`; the in-memory object is a `State`. The book never uses the two words interchangeably.
- Next: [Universal Lifecycle Pattern](../02-universal-lifecycle-pattern/README.md) formalizes the shape every lifecycle shares — creation, legal movement, termination.

## Further Reading

- David Harel, *Statecharts: A Visual Formalism for Complex Systems* (1987) — the origin of hierarchical states, guards, and the notation the UML state diagram descends from.
- Gamma, Helm, Johnson, Vlissides, *Design Patterns* — the State pattern chapter, which this handbook expands from ten pages to a book.
- Martin Fowler, *Domain-Specific Languages*, chapter on state machine DSLs — the clearest short treatment of representing a machine as data rather than as control flow.
