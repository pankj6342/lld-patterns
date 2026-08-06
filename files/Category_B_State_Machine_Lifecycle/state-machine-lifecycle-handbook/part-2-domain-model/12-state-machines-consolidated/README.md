# State Machines Consolidated

> Every noun from this Part, assembled into three complete, fully-labeled machines: a linear lifecycle, a cyclic lifecycle, and a hierarchical lifecycle.

**Depends on:** [Entities, Aggregates, Relationships](../01-entities-aggregates-relationships/README.md), [Context](../02-context/README.md), [State](../03-state/README.md), [Transition](../04-transition/README.md), [Guard](../05-guard/README.md), [Trigger and Event](../06-trigger-and-event/README.md), [Action](../07-action/README.md), [Terminal State](../08-terminal-state/README.md), [Transition Log and History](../09-transition-log-and-history/README.md), [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md), [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md)
**Used by:** [Part III — Layered Architecture for Stateful Systems](../../part-3-architecture/01-layered-architecture-for-stateful-systems/README.md), [Part VI — Case Studies](../../part-6-case-studies/01-vending-machine/README.md)

## Core Idea

Part II taught eleven concepts one at a time, each in its own chapter, each necessarily incomplete on its own. This chapter introduces nothing new. It assembles three complete machines — one linear, one cyclic, one hierarchical — so that Context, State, Transition, Guard, Trigger, Action, Terminal State, Transition Log, Timer, and Composite State can be seen doing their jobs together, in the shape they will actually take in Part VI's case studies.

## Concept

### Why a consolidation chapter earns its place

Each Part II chapter deliberately isolated one concept to explain it precisely — [Guard](../05-guard/README.md) in isolation from [Action](../07-action/README.md), [Transition Log](../09-transition-log-and-history/README.md) in isolation from the live `status` column. That isolation is pedagogically necessary and structurally misleading: no real machine has a Guard without a Transition to guard, or a Transition Log without Transitions to log. A reader who has only seen the pieces separately tends to under-estimate how much of the eleven chapters shows up in even a modest, three-state machine. This chapter corrects that by showing the whole apparatus at once, three times, across the three lifecycle shapes [Part I — Universal Lifecycle Pattern](../../part-1-foundations/02-universal-lifecycle-pattern/README.md) identified.

### Machine one: a linear lifecycle (order-shaped)

Linear lifecycles move forward through a strict sequence of non-terminal States toward one of several Terminal States, and — critically for this worked example — never return to an earlier State once they have left it, except via an explicit compensating path.

```mermaid
stateDiagram-v2
    [*] --> Placed : create

    Placed --> PaymentAuthorized : authorizePayment [cardValid && fundsAvailable] / reserveInventory
    Placed --> Cancelled : cancel / releaseNothingHeld

    PaymentAuthorized --> Fulfilling : beginFulfillment [inventoryReserved] / notifyWarehouse
    PaymentAuthorized --> Cancelled : cancel / voidAuthorization

    Fulfilling --> Shipped : confirmShipment [trackingNumberAssigned] / notifyCustomer
    Fulfilling --> Cancelled : cancel [!pickedYet] / releaseInventory, voidAuthorization
    Fulfilling --> PartiallyFulfilled : partialPick [someLinesOutOfStock] / notifyCustomer

    Shipped --> Delivered : deliveryConfirmed / captureFunds
    Shipped --> Returned : returnInitiated [withinReturnWindow] / issueRma

    PartiallyFulfilled --> Fulfilling : restockArrived / resumePicking
    PartiallyFulfilled --> Cancelled : cancel / releaseInventory, voidAuthorization

    Returned --> Refunded : refundProcessed / creditCustomer

    Delivered --> [*]
    Refunded --> [*]
    Cancelled --> [*]
```

Every element from Part II is present and namable:

| Part II concept | Where it appears in this machine |
|---|---|
| **Context** | The `Order` row: `id`, `status`, `version`, `created_at` |
| **State** | `Placed`, `PaymentAuthorized`, `Fulfilling`, `PartiallyFulfilled`, `Shipped`, `Returned` — six non-terminal States |
| **Terminal State** | `Delivered`, `Refunded`, `Cancelled` — three, not one; see [Terminal State](../08-terminal-state/README.md) on why a lifecycle rarely has exactly one ending |
| **Transition** | Each labeled arrow — e.g. `Fulfilling → Shipped` |
| **Trigger** | The word before the slash or bracket — `confirmShipment`, `cancel`, `deliveryConfirmed` |
| **Guard** | The bracketed condition — `[trackingNumberAssigned]`, `[!pickedYet]` |
| **Action** | The word after the slash — `notifyCustomer`, `captureFunds`, `voidAuthorization` |
| **Invalid Transition** | Implicit: `cancel` from `Shipped` has no declared edge and is rejected — see [Guard](../05-guard/README.md) |
| **Transition Log** | Not drawn — it is the append-only record of every edge actually taken, keyed to this Order's `id` |

Notice `Fulfilling → Cancelled` carries a Guard, `[!pickedYet]`, that `Placed → Cancelled` does not need. Cancellation is legal from three States but its consequences — and therefore its Guard and Actions — differ by origin State. This is precisely the situation [Guard](../05-guard/README.md) and [Transition](../04-transition/README.md) describe as "the same Trigger name, several distinct Transitions": `cancel` is one word and five different rules, disambiguated entirely by current State.

### Machine two: a cyclic lifecycle (device-shaped)

Cyclic lifecycles return to an earlier State — often their starting State — as ordinary, expected behavior rather than as an error path. The traffic light from the seed material is the canonical case, extended here with a fault path and a manual-override Timer to show the full Part II vocabulary rather than the three-state cycle alone.

```mermaid
stateDiagram-v2
    [*] --> Red

    Red --> Green : timerElapsed [redDuration reached] / armTimer(greenDuration)
    Green --> Yellow : timerElapsed [greenDuration reached] / armTimer(yellowDuration)
    Yellow --> Red : timerElapsed [yellowDuration reached] / armTimer(redDuration)

    Green --> Flashing : emergencyPreempt / cancelTimer, notifyIntersectionController
    Yellow --> Flashing : emergencyPreempt / cancelTimer, notifyIntersectionController
    Red --> Flashing : emergencyPreempt / cancelTimer, notifyIntersectionController

    Flashing --> Red : preemptCleared / armTimer(redDuration)

    Red --> Fault : hardwareFault / notifyMaintenanceSystem
    Green --> Fault : hardwareFault / notifyMaintenanceSystem
    Yellow --> Fault : hardwareFault / notifyMaintenanceSystem
    Flashing --> Fault : hardwareFault / notifyMaintenanceSystem

    Fault --> Red : technicianReset [diagnosticsPass] / armTimer(redDuration)
```

Two things about this machine are only visible once it is drawn whole. First, `Fault` is reachable from every other State and is not Terminal — a repairable machine returns to `Red` rather than ending, which distinguishes an operational fault from the Terminal-failure shape used in the order machine above. Second, every ordinary edge is [Trigger](../06-trigger-and-event/README.md)-driven by `timerElapsed`, which is exactly the pattern [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md) formalized: the clock is the Trigger, and each State's entry Action is what arms the *next* timer, so the cycle is self-sustaining without any external caller.

```mermaid
sequenceDiagram
    autonumber
    participant CLK as Scheduler
    participant TL as TrafficLight (Context)
    participant DB as transition_log

    CLK->>TL: timerElapsed (fired at redDuration)
    TL->>TL: evaluate Guard [redDuration reached] -> true
    TL->>DB: INSERT (from=RED, to=GREEN, trigger=timerElapsed)
    TL->>TL: status = GREEN, version += 1
    TL->>CLK: armTimer(greenDuration)
    Note over TL,CLK: the Action that fires on entering GREEN<br/>is what schedules the next Trigger
```

### Machine three: a hierarchical lifecycle (the ATM, revisited)

[Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md) already built this machine in full, including its resolution algorithm and its `status`/`substatus` persistence. It is reproduced here, unmodified, purely to sit alongside the other two shapes so the three can be compared directly:

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> SessionActive : insertCard [cardReadable]

    state SessionActive {
        [*] --> CardInserted
        CardInserted --> Authenticated : enterPin [pinValid]
        Authenticated --> Dispensing : selectWithdrawal [sufficientFunds && cashAvailable]
        Dispensing --> Authenticated : dispenseComplete [wantsAnotherTransaction]
    }

    SessionActive --> Idle : abort
    SessionActive --> Idle : sessionTimeout (timer)
    SessionActive --> Idle : dispenseComplete [!wantsAnotherTransaction]
    SessionActive --> CardRetained : enterPin [attempts >= 3]
    SessionActive --> OutOfService : hardwareFault

    CardRetained --> [*]
```

Placed next to the order and traffic-light machines, the pattern is visible: linear machines are dominated by business-Guard complexity (payment, inventory, shipping rules), cyclic machines are dominated by Timer-driven Actions, and hierarchical machines are dominated by shared-edge and shared-obligation management. All three are built from the same eleven concepts; only the *proportions* differ.

### The comparison that matters for Part III onward

| Property | Linear (Order) | Cyclic (Traffic Light) | Hierarchical (ATM) |
|---|---|---|---|
| Returns to an earlier State? | No (except explicit compensation) | Yes, by design | Only within a group |
| Dominant Trigger source | Commands (user/system actions) | Timer | Mixed: commands + one Timer |
| Terminal States | Several, distinct outcomes | None in normal operation | One, session-scoped (`CardRetained`) |
| Guard complexity | High — business rules | Low — mostly duration checks | Moderate — auth and hardware checks |
| Persistence shape | `status` + Transition Log | `status` + Transition Log | `status` + `substatus` + Transition Log |
| Where most bugs occur | Missing Guard on a late-stage cancel | Timer not re-armed on an edge | Parent edge skipping child exit Action |

This table is the bridge into Part III: the architecture chosen to evaluate Guards and dispatch Actions — [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) — should be chosen based on which of these three shapes (or which mixture) the system being built actually is, not on a generic preference for one mechanism.

## Model / Design

A single Java representation can express all three machines, because the difference between them is data (which States, which Triggers, which Guards) rather than mechanism. The transition table shape from [Transition](../04-transition/README.md) is reused here unmodified to make that point concrete:

```java
package com.handbook.statemachine.domain;

public record TransitionRule<S, T>(
        S from,
        T trigger,
        S to,
        Guard<S, T> guard,
        List<ActionSpec> actions
) { }

public final class TransitionTable<S, T> {
    private final Map<S, List<TransitionRule<S, T>>> byOrigin;

    public Optional<TransitionRule<S, T>> resolve(S current, T trigger, Object contextSnapshot) {
        return byOrigin.getOrDefault(current, List.of()).stream()
                .filter(r -> r.trigger().equals(trigger))
                .filter(r -> r.guard().test(contextSnapshot, trigger).permitted())
                .findFirst();
    }
}
```

The order machine, the traffic-light machine, and the ATM's flat edges (its composite resolution layers on top, per [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md)) are all just different `List<TransitionRule<S, T>>` instances passed to the same `TransitionTable`. This is the single strongest argument, made concretely rather than abstractly, for preferring an explicit, data-driven Transition model over three separate hand-written `if/else` implementations — the engine that resolves and applies a Transition is written once, in Part III, and every machine in Part VI is a configuration of it, not a reimplementation.

## Tradeoffs

| Decision | Consideration |
|---|---|
| Drawing all Guards and Actions inline vs. a separate table | Inline (as above) is better for teaching and code review; a separate table scales better once a machine exceeds roughly 15 edges, because the diagram becomes unreadable before the table does |
| Modelling cancellation as one Trigger with several Guarded Transitions vs. several distinctly-named Triggers (`cancelBeforePick`, `cancelAfterPick`) | One Trigger name with per-origin Guards (used above) keeps the caller's contract simple — "call cancel" — at the cost of the Guard needing to know the origin State; prefer this unless the caller genuinely has different information available at each origin |
| Showing the Fault path from every State individually vs. as a Composite State's shared edge | The traffic light above draws it four times for clarity in a consolidation chapter; a production diagram of the same machine should use the Composite technique from [Chapter 11](../11-composite-and-hierarchical-state/README.md) to declare it once |

## Interview Angle

- A strong signal in an interview is drawing the lifecycle shape (linear vs. cyclic vs. hierarchical) *before* naming a single State, because the shape determines which Part II concepts will carry the most weight — a candidate who says "this is cyclic, so I expect Timers to dominate the design" is reasoning from structure, not guessing at boxes.
- Asked to add a feature to an existing machine (e.g., "add a return window to the order lifecycle"), the strong move is identifying which existing State the new Transition attaches to and what Guard makes it safe — `Returned` attaching to `Shipped` with a `[withinReturnWindow]` Guard above — rather than inventing new States speculatively.
- A common tell of a shallow understanding is treating every lifecycle as linear-with-a-cancel-path. Ask "does anything in this system legitimately cycle?" — traffic lights, retry loops, and multi-attempt authentication all do, and missing that produces a State explosion (`CardInsertedAttempt1`, `CardInsertedAttempt2`, ...).

## Key Takeaways

- Three lifecycle shapes recur across nearly all real systems: linear (business process to one of several outcomes), cyclic (returns to an earlier State by design), and hierarchical (shared edges/obligations grouped under a Composite State).
- Every shape is built from the same eleven Part II concepts; the shapes differ only in which concepts dominate — Guards for linear, Timers for cyclic, shared-edge management for hierarchical.
- The same generic `TransitionTable` engine can drive all three, which is the practical payoff of modelling Transitions as data rather than as hand-written control flow per machine.
- Identifying a system's dominant shape before modelling its States is a fast, reliable way to anticipate where its complexity — and its bugs — will concentrate.
- Next: [Part III — Layered Architecture for Stateful Systems](../../part-3-architecture/01-layered-architecture-for-stateful-systems/README.md) builds the engine that resolves and applies Transitions for any of these three shapes.
