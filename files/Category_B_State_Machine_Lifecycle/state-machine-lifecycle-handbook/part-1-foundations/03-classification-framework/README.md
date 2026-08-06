# Classification Framework

> The axes along which state machines actually differ — and why "explicit vs implicit" is the only axis with a wrong answer.

**Depends on:** [Understanding State-Machine Systems](../01-understanding-state-machine-systems/README.md), [Universal Lifecycle Pattern](../02-universal-lifecycle-pattern/README.md)
**Used by:** [State Models](../04-state-models/README.md), [Transition Models](../05-transition-models/README.md), [Explicit vs Implicit Modeling](../../part-3-architecture/03-explicit-vs-implicit-modeling/README.md)

## Core Idea

Once the universal shape is understood, the useful question stops being "is this a state machine?" and becomes "*what kind* of state machine is this?" — because the kind determines the implementation. Seven axes cover essentially every practical variation: state-space cardinality, hierarchy, determinism, representation explicitness, Trigger source, Action placement, and state ownership.

Six of the seven are genuine tradeoffs with defensible answers on both sides. One — explicit versus implicit representation — is not a tradeoff. Implicit state, spread across independent boolean flags, is almost always a defect, and this chapter explains precisely what it destroys.

## Concept

### Axis 1 — State-space cardinality

The set of States must be finite for the machine to be analyzable, but "finite" hides three very different situations.

**Small and finite** (3–15 States). A vending machine, a traffic light, a trip. The entire State set fits on a whiteboard and every Transition can be enumerated and reviewed. This is the regime the State pattern and hand-written transition tables were designed for, and the overwhelming majority of business lifecycles live here.

**Combinatorially large but finite.** The trap case. Suppose an order tracks payment (2 values), packing (2), shipping (3), and refund (2). The naive product is 24 States, most of which are nonsensical (`Refunded` while `Unpaid`). Engineers hit this and conclude "state machines don't scale", which is the wrong lesson. The right lesson is that a combinatorial explosion is a sign of **orthogonal regions**: several small independent machines that were accidentally multiplied into one. Payment status and shipping status are two machines on the same Context, not one machine with 24 States.

```mermaid
stateDiagram-v2
    state "Order (two orthogonal regions)" as Order {
        state "Payment region" as P {
            [*] --> Unpaid : create
            Unpaid --> Paid : paymentCaptured [amountMatches]
            Paid --> Refunded : refundIssued [refundable]
        }
        state "Fulfilment region" as F {
            [*] --> Pending : create
            Pending --> Packed : picked [allItemsAvailable]
            Packed --> Shipped : carrierAccepted
            Shipped --> Delivered : deliveryConfirmed
        }
    }
```

Two regions of 3 and 4 States replace a 12-State product, and the illegal combinations disappear because they were never representable. The cost is that cross-region Guards now exist (`picked` requires `Payment == Paid`), which must be written down deliberately. That cost is far smaller than maintaining a 24-State table where two-thirds of the cells are "impossible".

**Theoretically unbounded.** If the "State" includes a numeric quantity — a balance, an elapsed duration, a retry counter — the state space is unbounded and no longer a finite state machine in the formal sense. The resolution is a hard modelling rule: **quantities are Context data, not State.** A vending machine's `balance` is not part of its State; `HasMoney` is. The balance participates in Guards; it does not multiply the State set. Getting this boundary right is the subject of [State Models](../04-state-models/README.md), and it is the single most common source of unmanageable diagrams.

### Axis 2 — Flat versus hierarchical

A flat machine has one level: every State is a peer. A hierarchical (composite) machine nests a sub-machine inside a State.

Hierarchy pays for itself when several States share entry/exit behavior or share outgoing edges. The ATM is the canonical case: `CardInserted`, `Authenticated`, and `SelectingTransaction` all must eject the card and return to `Idle` on `cancel` or on `sessionTimeout`. Flat, that is six near-identical edges. Composite, it is two.

```mermaid
stateDiagram-v2
    [*] --> Idle : powerOn
    Idle --> Session : insertCard [cardReadable]
    state Session {
        [*] --> AwaitingPin
        AwaitingPin --> Authenticated : enterPin [pinCorrect]
        AwaitingPin --> AwaitingPin : enterPin [attempts < 3]
        Authenticated --> Dispensing : withdraw [funds and cashAvailable]
        Dispensing --> Authenticated : dispenseComplete
    }
    Session --> Idle : cancel
    Session --> Idle : sessionTimeout [idle >= 30s]
    Session --> CardRetained : enterPin [attempts >= 3]
    CardRetained --> Idle : serviceReset
```

The `Session --> Idle : cancel` edge is declared once and applies from every nested State — that is the entire value proposition of hierarchy. The exit Action (eject card, clear session account) attaches to `Session`, so it cannot be forgotten on one of the inner States.

Hierarchy costs comprehension and tooling. Persisting a composite State requires either a compound status (`SESSION.AWAITING_PIN`) or two columns, both of which complicate queries. The rule of thumb: introduce hierarchy when three or more States would otherwise duplicate the same edge or the same entry/exit Action, and not before. [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) treats the persistence question in full.

### Axis 3 — Deterministic versus non-deterministic

A deterministic machine satisfies: for a given source State and a given Trigger, at most one Transition is enabled. Business systems should be deterministic, and non-determinism in them is nearly always accidental.

Accidental non-determinism arises from **overlapping Guards on the same Trigger from the same State**:

```mermaid
stateDiagram-v2
    Requested --> DriverAssigned : driverAccepted [driverRating >= 4.0]
    Requested --> PremiumAssigned : driverAccepted [driverIsPremium]
```

A premium driver rated 4.6 satisfies both Guards. Which edge fires is then decided by declaration order — an implementation detail masquerading as business logic, and one that silently changes when someone reorders a map literal. The fix is to make Guards mutually exclusive by construction (`driverIsPremium` on the first, `[driverRating >= 4.0 and not driverIsPremium]` on the second) or to declare an explicit priority and document it. Either is acceptable; leaving it implicit is not.

Genuine non-determinism is real in two places. **Probabilistic machines** — game character AI, load-shedding policies, chaos testing — choose an outgoing edge by weighted random selection, and the weights are domain data. **Race-decided machines** — an authorization that resolves to `Approved` or `Declined` depending on which upstream response arrives first — are deterministic given the input sequence but non-deterministic given only the current State. The second case is not really non-determinism; it is a machine whose Trigger set includes events whose arrival order is not controlled, and the correct treatment is ordering and duplicate handling, covered in [Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md).

### Axis 4 — Explicit versus implicit representation

This is the axis with a wrong answer. An **explicit** machine represents the current State in exactly one place: a single enum column, a single State object reference. An **implicit** machine scatters it across independent booleans:

```java
// Implicit state. 2^5 = 32 representable combinations; ~6 are legal.
class Trip {
    boolean driverAssigned;
    boolean started;
    boolean completed;
    boolean cancelled;
    boolean paid;
}
```

Four specific guarantees are destroyed, and it is worth being precise about each because the argument "but booleans are simpler" only survives vagueness.

**The exactly-one-State invariant becomes unrepresentable.** `completed = true, cancelled = true` compiles, persists, and is meaningless. Nothing in the type system or the schema prevents it. In an explicit model that row cannot exist.

**The legal edge set cannot be expressed.** Reachability and the trap-State check from [Universal Lifecycle Pattern](../02-universal-lifecycle-pattern/README.md) require a node set and an edge set. Boolean soup has neither. There is no artifact to walk, so no design property can be verified.

**Every read site re-derives the State, differently.** One query filters `WHERE completed = false AND cancelled = false`; another uses `WHERE started = true AND completed = false`. These disagree about a trip that was cancelled before starting. The disagreement is not a bug in either query — it is a bug in the representation, and it appears once per reader.

**Concurrency control has no anchor.** Two writers setting two different flags on the same row both "succeed" and produce a combination neither intended. With a single status column plus a `version`, the second writer's compare-and-swap fails and the conflict is detected. This is the reason the implicit model is not merely inelegant but incorrect under load.

The single legitimate use of an auxiliary boolean is as a *derived, denormalized* read optimization — a `is_active` column maintained by a trigger or generated from `status`, never written independently:

```sql
ALTER TABLE trips ADD COLUMN is_active BOOLEAN
    GENERATED ALWAYS AS (status NOT IN ('COMPLETED','CANCELLED','EXPIRED')) STORED;
```

The value is computed from `status`, so it cannot disagree with it. Derived flags are fine. Authoritative flags are not.

There is one nuance worth conceding: **orthogonal regions look like boolean soup and are not.** `payment_status` and `fulfilment_status` as two columns is correct modelling, because they are two machines. The distinction is whether each column is itself a complete State of an independent machine with its own edge set, or whether it is one bit of a State that has been shredded across several fields.

### Axis 5 — Trigger source

| Source | Trigger arrives as | Characteristic problem | Domains |
|---|---|---|---|
| **Command-driven** | A synchronous request from an actor with a caller waiting | Rejection must be returned meaningfully to the caller | Vending machine, ATM, cancel/refund APIs |
| **Event-driven** | An asynchronous message from another system | Duplicates, out-of-order arrival, no caller to report to | Trip, order, payment webhooks |
| **Timer-driven** | Elapsed time, with no external actor at all | Clock drift, missed ticks after downtime, catch-up storms | Traffic light, subscription dunning, session expiry |

The axis matters because it determines *where the hard problems are*. A command-driven machine's difficulty is API design and error semantics: what HTTP status does a rejected Transition return, and how does the client distinguish "you asked too early" from "you asked twice". An event-driven machine's difficulty is that the same Trigger will arrive twice and in the wrong order, and there is no caller to whom rejection can be reported — a rejected event must be logged, metered, and possibly dead-lettered. A timer-driven machine's difficulty is that time is not a reliable Trigger source: a service down for twenty minutes wakes to find ten thousand subscriptions whose grace period expired, all firing at once.

Most real systems are mixed, and the mix should be stated explicitly per Transition rather than per machine. A trip is event-driven for `driverAccepted`, command-driven for `riderCancelled`, and timer-driven for `searchTimeout`. Those three edges need three different reliability strategies on the same diagram.

### Axis 6 — Action placement (Moore versus Mealy)

The classical distinction. In a **Moore** machine, output depends only on the State: Actions attach to State entry and exit. In a **Mealy** machine, output depends on State plus Trigger: Actions attach to the Transition itself.

Practically, Moore-style entry Actions are more robust because they fire no matter which edge arrived. If every path into `Cancelled` must issue a refund, an entry Action on `Cancelled` cannot be forgotten when a fourth cancel edge is added six months later — whereas a per-Transition Action must be remembered on all four. Mealy-style Transition Actions are necessary when the Action depends on *how* the State was reached: entering `Requested` from `[*]` should notify a rider; re-entering `Requested` from `DriverAssigned` after a driver cancellation should notify the rider *differently*.

The practical guidance is a hybrid, and it is developed in [Triggers vs Actions vs Side Effects](../07-triggers-vs-actions-vs-side-effects/README.md): invariant consequences of *being in* a State go on entry; consequences that depend on the path go on the Transition.

### Axis 7 — State ownership and durability

Where the authoritative current State lives, and how long it survives.

**In-memory, single owner.** An embedded vending machine controller or a game character. State lives in RAM, one process owns it, and a power cycle legitimately resets the machine. Simplest possible case; no persistence, no concurrency, no recovery. Most textbook state machine examples silently assume this, which is why they are so misleading for backend work.

**Persisted, single logical owner.** A trip row in Postgres, mutated by a horizontally scaled stateless service. Many processes can attempt Transitions; the database row is the authority and the `version` column arbitrates. This is the regime nearly all of this handbook's backend content targets.

**Distributed, contested ownership.** The State exists in several places at once — a physical ATM's local State and the bank's server-side session State, or a trip's State on a driver's offline phone and in the backend. There is no single authority, only a reconciliation policy. This is genuinely hard and is deferred to [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md).

## Model / Design

Applying all seven axes to the domains this book uses as case studies:

| Domain | Cardinality | Hierarchy | Determinism | Trigger source | Action placement | Ownership |
|---|---|---|---|---|---|---|
| Vending machine | Small (4–6) | Flat | Deterministic | Command | Transition | In-memory, single |
| Traffic light | Small (3–4) | Composite at intersection level | Deterministic | Timer | Entry (lamp switch) | In-memory, single |
| ATM | Small, composite session | Hierarchical | Deterministic | Command | Both | Distributed (device + bank) |
| Trip | Small (5–6) | Flat | Deterministic | Event + timer | Both | Persisted, single |
| Order | Two orthogonal regions | Regions | Deterministic | Event + command | Entry | Persisted, single |
| Approval workflow | Small, data-configured | Composite per step | Deterministic | Command | Transition | Persisted, single |
| Elevator | Small (4–5) per car | Composite (car within bank) | Deterministic | Event + timer | Entry | In-memory + persisted |
| Media player session | Small (4) | Flat, cyclic | Deterministic | Command + event | Entry | Client-owned, server-mirrored |
| Subscription | Small (5) | Flat, cyclic mid-life | Deterministic | Timer + event | Entry | Persisted, single |
| Connection/session | Small (TCP: 11) | Flat | Deterministic | Event + timer | Transition | Per-endpoint, contested |
| Game character | Small, layered | Hierarchical | **Probabilistic** | Event + timer | Entry | In-memory, single |
| Generic engine | Configurable | Configurable | Configurable | All three | Configurable | Persisted, single |

Two observations from the table. First, almost everything is small and deterministic — the exotic cases (probabilistic, unbounded) are rare enough that a design starting from "small, flat, deterministic, persisted" is right most of the time and can be extended when a specific axis demands it. Second, `Hierarchy` and `Ownership` are the axes that most often get answered wrongly at design time, because both look like implementation details and both are extremely expensive to change later.

The classification, as a decision procedure:

```mermaid
flowchart TD
    A[Enumerate candidate States] --> B{More than ~15,<br/>mostly nonsensical combos?}
    B -->|Yes| C[Split into orthogonal regions]
    B -->|No| D{Do 3+ States share<br/>the same edge or entry/exit Action?}
    C --> D
    D -->|Yes| E[Introduce a Composite State]
    D -->|No| F{Any two edges share<br/>source State and Trigger?}
    E --> F
    F -->|Yes| G[Make Guards mutually exclusive<br/>or declare priority]
    F -->|No| H{Is current State in one field?}
    G --> H
    H -->|No| I[Consolidate to one status column<br/>plus derived flags only]
    H -->|Yes| J{Trigger sources per edge?}
    I --> J
    J --> K[Command: API error semantics<br/>Event: dedupe + ordering<br/>Timer: drift + catch-up]
    K --> L{Who owns authoritative State?}
    L --> M[Single row + version, or<br/>explicit reconciliation policy]
```

## Code

Making non-determinism impossible to introduce accidentally is worth a few lines of startup or test-time validation, because the failure it prevents — behavior depending on map iteration order — is close to undebuggable in production.

```java
package com.handbook.statemachine.foundations;

record EdgeKey(TripStatus from, TripTrigger trigger) { }

/**
 * Rejects a declaration set in which two edges share (source State, Trigger)
 * without a declared priority. Run from a unit test, not at request time.
 */
static void assertDeterministic(List<TransitionDeclaration> declarations) {
    Map<EdgeKey, List<TransitionDeclaration>> grouped = declarations.stream()
        .collect(Collectors.groupingBy(d -> new EdgeKey(d.from(), d.trigger())));

    grouped.forEach((key, group) -> {
        if (group.size() > 1 && group.stream().anyMatch(d -> d.priority() == null)) {
            throw new IllegalStateException(
                "Non-deterministic edge %s: %d candidates, priorities not declared"
                    .formatted(key, group.size()));
        }
    });
}
```

Orthogonal regions, expressed as what they are — two independent machines sharing one Context — with the cross-region dependency stated as a Guard rather than hidden in method ordering:

```java
public enum PaymentStatus { UNPAID, PAID, REFUNDED }
public enum FulfilmentStatus { PENDING, PACKED, SHIPPED, DELIVERED }

public class Order {
    private PaymentStatus paymentStatus = PaymentStatus.UNPAID;
    private FulfilmentStatus fulfilmentStatus = FulfilmentStatus.PENDING;

    /** Cross-region Guard: fulfilment cannot advance until payment has settled. */
    public void markPacked() {
        if (paymentStatus != PaymentStatus.PAID) {
            throw new GuardFailedException("packed requires PAID, was " + paymentStatus);
        }
        if (fulfilmentStatus != FulfilmentStatus.PENDING) {
            throw new InvalidTransitionException(fulfilmentStatus, "markPacked");
        }
        this.fulfilmentStatus = FulfilmentStatus.PACKED;
    }
}
```

The two enums are not boolean soup because each is a complete State of an independently meaningful machine with its own edge set. The give-away that a design has slipped into soup is a field whose value only makes sense in combination with another field's value.

## Database

Orthogonal regions get one column each, and cross-region illegal combinations are excluded in the schema so that an application bug cannot persist nonsense:

```sql
CREATE TABLE orders (
    id                 UUID        PRIMARY KEY,
    payment_status     VARCHAR(16) NOT NULL DEFAULT 'UNPAID',
    fulfilment_status  VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    version            BIGINT      NOT NULL DEFAULT 0,
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT orders_payment_valid   CHECK (payment_status IN ('UNPAID','PAID','REFUNDED')),
    CONSTRAINT orders_fulfil_valid    CHECK (fulfilment_status IN ('PENDING','PACKED','SHIPPED','DELIVERED')),
    -- The cross-region invariant, enforced where it cannot be bypassed.
    CONSTRAINT orders_no_fulfil_before_pay CHECK (
        fulfilment_status = 'PENDING' OR payment_status <> 'UNPAID')
);
```

For a hierarchical machine, the choice is a single dotted status or a parent/child pair. A single column keeps queries and indexes simple and keeps the "exactly one State" property obvious:

```sql
-- Composite State as one dotted value: simple, queryable with a prefix match.
ALTER TABLE atm_sessions ADD COLUMN status VARCHAR(48) NOT NULL;
-- Values: 'IDLE', 'SESSION.AWAITING_PIN', 'SESSION.AUTHENTICATED', 'CARD_RETAINED'

-- "All sessions inside the composite Session state", without a second column.
CREATE INDEX idx_atm_sessions_status ON atm_sessions (status);
SELECT * FROM atm_sessions WHERE status LIKE 'SESSION.%';
```

The alternative — `parent_status` and `child_status` columns — makes the prefix query an equality query but reintroduces a consistency problem (a child value that does not belong to the recorded parent). Prefer the dotted single column unless the sub-machine is deep enough that prefix matching becomes unwieldy.

## Tradeoffs

| Axis | Option A | Option B | Position |
|---|---|---|---|
| Cardinality | One machine with the full product of States | Orthogonal regions | Regions as soon as the product contains nonsensical combinations |
| Hierarchy | Flat, duplicate edges | Composite State | Composite once 3+ States share an edge or entry/exit Action; flat below that |
| Determinism | Rely on declaration order | Mutually exclusive Guards or declared priority | Mutually exclusive Guards; order-dependence is a latent bug |
| Representation | Independent boolean flags | Single status field | Single field, always. Booleans only as generated/derived columns |
| Trigger source | One reliability strategy per machine | Per-edge strategy | Per-edge — commands, events, and timers fail differently |
| Action placement | All Actions on Transitions | Entry/exit Actions | Entry for path-independent consequences, Transition for path-dependent |
| Ownership | Assume a single authority | Explicit reconciliation policy | Single authority where the domain allows it; be explicit when it does not |
| Composite persistence | Dotted single column | Parent + child columns | Dotted single column; preserves the one-State invariant |

## Interview Angle

- Being handed a domain and immediately classifying it — "small finite, flat, deterministic, event-driven with one timer edge, persisted single-owner" — front-loads the design conversation and pre-empts half the follow-ups.
- The state-explosion trap is a common deliberate setup. An interviewer who adds "and it also tracks refund status, and gift-wrap status, and customs status" is testing whether the candidate multiplies States or recognizes orthogonal regions. Multiplying is the wrong answer.
- Proposing independent boolean flags is a hard negative signal. The recoverable version of that answer names why: the exactly-one-State invariant, the missing edge set, divergent read filters, and no anchor for optimistic locking.
- "Is your machine deterministic?" is really "have you checked whether two Guards can both be true?" Answering with the mutual-exclusion or explicit-priority rule shows the candidate has debugged this before.
- Naming the Trigger source per edge, rather than for the machine as a whole, tends to surface the timer edges that most candidates forget entirely — and timer edges are where liveness comes from.

## Key Takeaways

- Seven axes classify essentially every state machine: cardinality, hierarchy, determinism, representation, Trigger source, Action placement, ownership.
- A combinatorial state explosion means orthogonal regions were multiplied together, not that state machines fail to scale.
- Quantities (balances, counters, durations) are Context data participating in Guards, never States. This is what keeps the State set finite.
- Hierarchy earns its cost when three or more States share an edge or an entry/exit Action; below that it is overhead.
- Overlapping Guards on the same source State and Trigger make behavior depend on declaration order — make Guards mutually exclusive or declare priority explicitly.
- Implicit state as independent booleans is a defect, not a tradeoff: it destroys the one-State invariant, the edge set, consistent reads, and optimistic locking. Derived/generated flags are fine.
- Trigger source is a per-edge property, and each source has a distinct failure mode: commands need error semantics, events need dedupe and ordering, timers need drift and catch-up handling.
- Next: [State Models](../04-state-models/README.md) works through the concrete shapes a State can take in code.
