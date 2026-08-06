# Triggers vs Actions vs Side Effects

> Three concepts that collapse into "the thing that happens" in careless designs: what requests a Transition, what runs because one succeeded, and which of those consequences escape the process.

**Depends on:** [Transition Models](../05-transition-models/README.md), [Guards and Invariants](../06-guards-and-invariants/README.md)
**Used by:** [Domain Boundaries](../08-domain-boundaries/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md)

## Core Idea

A **Trigger** is a request: it asks for a Transition and may be refused. An **Action** is a consequence: it runs only because a Transition already succeeded, and it cannot refuse. A **side effect** is an Action whose consequence is visible outside the process — cash leaves a cassette, an email is sent, a card is charged — and is therefore not undoable by rolling back a transaction.

Conflating any two of the three produces a specific defect. Trigger-as-Action means something happened that was never permitted. Action-as-Guard means a "consequence" can veto a Transition that the machine already committed to. And treating a side effect like an internal Action means a retry does it twice.

## Concept

### The three positions in the pipeline

```mermaid
flowchart TD
    TR["Trigger<br/>a request — may be refused"] --> LOOKUP{"Transition defined for<br/>source State + Trigger?"}
    LOOKUP -->|no| REJ1["Invalid Transition — rejected"]
    LOOKUP -->|yes| G{"Guard holds?"}
    G -->|no| REJ2["Rejected, typed"]
    G -->|yes| COMMIT["State change + Transition Log<br/>one transaction"]
    COMMIT --> IA["Internal Actions<br/>in-process, transactional, undoable"]
    COMMIT --> EA["External side effects<br/>escape the process, not undoable"]
    IA --> DONE[Transition complete]
    EA --> DONE
```

The vertical position in that diagram is the whole content of this chapter. Everything above `COMMIT` can say no. Everything below it cannot.

### Triggers: three sources, one shape

A Trigger names the requested move and carries the data the Guard and Action need. Its three sources differ operationally ([Chapter 3](../03-classification-framework/README.md)) but the shape is identical: an immutable value object.

```java
public sealed interface TripTrigger permits AssignDriver, StartTrip, CompleteTrip, Cancel, MatchingTimeout {
    /** Stable identity — the deduplication key for at-least-once sources. */
    UUID triggerId();
    /** When the stimulus occurred, supplied by the caller, never read from the clock in a Guard. */
    Instant firedAt();
}

public record CompleteTrip(UUID triggerId, Instant firedAt, Location dropoff, Distance actualDistance)
        implements TripTrigger { }
```

Two fields do the heavy lifting. `triggerId` gives the Trigger an identity independent of its content, which is what makes "have we already applied this?" answerable — and it is the value carried into the `transition_log.trigger_id` unique index from [Chapter 5](../05-transition-models/README.md). `firedAt` keeps Guards pure by supplying time as data.

The naming convention matters and is the inverse of event naming. A Trigger is imperative and present-tense — `CompleteTrip`, `AssignDriver`, `SelectProduct` — because it *requests*. A past-tense name (`TripCompleted`) denotes a fact that already happened, which is an *output* of a Transition, not an input to one. Systems that use `TripCompleted` as the Trigger for the completing Transition have named the request after its own consequence, and the confusion propagates: consumers cannot tell whether receiving that message means "please complete" or "it is complete."

An external Trigger is often a past-tense event from another service — `payment.captured` arriving from a broker. That is consistent: it is a fact *in the payment domain* which functions as a *request* in the order domain. The translation should be explicit at the boundary: the adapter converts the incoming `PaymentCaptured` event into a `ConfirmPayment` Trigger. Skipping the translation is how event names leak into domain code and blur the line.

### Actions: entry, exit, and transition

An Action runs because a Transition succeeded. Three attachment points exist, and they are not interchangeable.

| Kind | Runs when | Reusability | Typical use |
|---|---|---|---|
| **Exit Action** | Leaving a State, on any outgoing Transition | Shared by all edges out of the State | Cancel the State's timer; release a resource held only in that State |
| **Transition Action** | On one specific edge | Specific to that source/Trigger/target | Compute a fare; charge a cancellation fee |
| **Entry Action** | Entering a State, on any incoming Transition | Shared by all edges into the State | Start the State's timeout; publish "now in this State" |

Execution order for a Transition from A to B is fixed: exit Action of A, then the Transition Action, then entry Action of B. Depending on any other order — for instance an entry Action that assumes the previous State's timer is still live — is a latent bug that surfaces when a new edge is added.

The reason to use entry and exit Actions rather than putting everything on the edge is the same reason composite States exist: with five incoming edges to `REQUESTED`, the "start the 120-second matching timer" logic appears once as an entry Action instead of five times. And critically, adding a *sixth* edge later gets the timer for free, whereas the five-copies version gets a Trip that sits in `REQUESTED` forever.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestRide [noActiveTrip]
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    DriverAssigned --> Requested : driverCancelled [attempts < 3]
    DriverAssigned --> InProgress : startTrip [withinPickupRadius]
    InProgress --> Completed : completeTrip [withinDropoffRadius]
    Requested --> Cancelled : matchingTimeout [elapsed >= 120s]
    DriverAssigned --> Cancelled : cancel [requesterIsRider]

    note right of Requested
        onEntry: start 120s matching timer,
        publish trip.requested
        onExit: cancel matching timer
    end note

    note right of InProgress
        onEntry: start fare metering
        onExit: stop fare metering,
        freeze distance
    end note
```

Both edges into `Requested` — initial creation and driver-cancellation rollback — get the timer. Both edges out of it cancel it. Neither the creation path nor the rollback path has to remember.

The rule that keeps Actions honest: **an Action cannot veto.** By the time it runs, the State has changed and been recorded. An Action that throws does not un-happen the Transition; it leaves the Context in the new State with the consequence half-applied. That is not a reason to allow vetoing — it is the reason all conditions must be in Guards, and the reason Action failure needs its own handling strategy rather than being allowed to propagate as if it were a rejection.

### Internal Actions versus externally visible side effects

This is the distinction that determines how much machinery a Transition needs.

An **internal Action** changes only in-process or in-transaction state. Incrementing `reassignmentAttempts`, setting `fare`, appending to the Transition Log. It is inside the database transaction, so it commits or rolls back atomically with the State change. Re-running it after a rollback is harmless because the rollback erased it.

An **externally visible side effect** changes something the transaction does not control. Cash physically dispensed. A card charged at a payment provider. An email delivered. An event published to a broker another team consumes. A traffic light bulb energized.

```mermaid
flowchart LR
    subgraph INSIDE["Inside the transaction — undoable"]
        I1["fare = computed value"]
        I2["attempts += 1"]
        I3["transition_log row appended"]
        I4["driver.activeTripCount -= 1"]
    end
    subgraph OUTSIDE["Outside the transaction — NOT undoable"]
        O1["Card charged at PSP"]
        O2["Receipt email sent"]
        O3["trip.completed published"]
        O4["Cash counted out of cassette"]
        O5["Push notification delivered"]
    end
```

Four properties make the right column dangerous, and each one is a whole topic later in the book.

**They cannot be rolled back.** If the transaction commits the State change and then the process dies before the email, the email is missing. If the email sends and then the transaction rolls back, the customer has a receipt for a Trip that is still `IN_PROGRESS`. There is no ordering of two non-transactional operations that is safe by itself, which is the dual-write problem, and its standard answer is the transactional outbox — write the *intent* to send inside the transaction, dispatch it afterwards from a separate reader. [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) develops this.

**They must be idempotent, because they will be retried.** Any at-least-once path — a message redelivery, a client retry, an outbox re-dispatch — can run the side effect twice. Charging a card twice is a refund and an apology; dispensing cash twice is unrecoverable. The mechanism is an idempotency key derived from the Transition, not from the attempt: `tripId + transitionName + triggerId`. [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) is the full treatment.

**They may need ordering.** "Trip started" then "trip completed" arriving out of order at a consumer produces a nonsense state downstream. Internal Actions are naturally ordered by the transaction; external ones need a sequence number or a per-Context partition key.

**They can be slow and can fail independently.** A payment provider timing out must not hold a database transaction open, and must not make the State change fail — the Trip *did* complete regardless of whether the receipt sent. This is the strongest argument for dispatching external side effects after commit rather than within it.

The practical rule that follows: **internal Actions run inside the transaction; external side effects are recorded as intent inside the transaction and dispatched after it commits.** The State change is never made contingent on an external system's availability.

```java
@Transactional
public TransitionResult complete(UUID tripId, CompleteTrip trigger) {
    Trip trip = repository.findByIdForUpdate(tripId).orElseThrow();

    GuardResult guard = guards.completePermitted().evaluate(trip, trigger);
    if (!guard.permitted()) throw new GuardFailedException(guard);

    TripStatus from = trip.status();
    Money fare = pricing.calculate(trip, trigger.actualDistance());  // internal Action

    trip.completeWith(fare, trigger.firedAt());                       // State change
    transitionLog.append(trip, "trip.complete", from, trigger);       // internal Action
    driverRoster.release(trip.driverId());                            // internal Action

    // External side effects: intent recorded here, dispatched after commit.
    outbox.enqueue(ChargeRider.of(trip, fare, idempotencyKeyFor(trip, "trip.complete", trigger)));
    outbox.enqueue(SendReceipt.of(trip, fare));
    outbox.enqueue(DomainEvent.of("trip.completed", trip.id(), trip.version()));

    return TransitionResult.applied(from, trip.status(), "trip.complete");
}
```

Everything in that method either commits together or not at all. Nothing external is attempted while the transaction is open. The idempotency key is derived from `(tripId, transitionName, triggerId)`, so an outbox redelivery reaching the payment provider twice results in one charge.

### The vending machine as the clearest case

The seed pseudocode dispenses a product and returns change inside the `DispensingState` handler. Physically, both are irreversible mechanical Actions, and the interesting question is what happens between them.

```mermaid
stateDiagram-v2
    [*] --> Idle : powerOn
    Idle --> HasMoney : insertMoney [amount > 0]
    HasMoney --> Dispensing : selectProduct [inStock and balance >= price]
    Dispensing --> ReturningChange : productDispensed [motorReportedSuccess]
    Dispensing --> Refunding : dispenseFailed [motorStalled]
    ReturningChange --> Idle : changeReturned [changeDue == 0]
    ReturningChange --> OutOfService : changeUnavailable [coinHopperEmpty]
    Refunding --> Idle : refundComplete
    Refunding --> OutOfService : refundFailed [coinHopperEmpty]
    OutOfService --> Idle : technicianReset [hoppersRefilled]
```

Note what modelling forces into the open. `Dispensing` and `ReturningChange` are separate States precisely *because* each contains one irreversible side effect and the machine can fail between them. A single `Dispensing` State that dispenses and returns change as one Action has no way to represent "product delivered, change owed" — so a power cut at that moment loses the customer's money with no record. Splitting the States makes that condition a persisted, recoverable position: on restart the machine reads `ReturningChange` and completes the obligation.

This generalizes. **Whenever a Transition would contain two irreversible external side effects, consider splitting it into two Transitions with a State between them.** The intermediate State is what makes partial completion recoverable rather than lost. The same reasoning produces `Dispensing` versus `Settling` in an ATM and `Shipped` versus `Invoiced` in an order.

### Deciding how much machinery an Action needs

| Question | Internal Action | External side effect |
|---|---|---|
| Rolls back with the transaction? | Yes | No |
| Needs an idempotency key? | No | Yes, always |
| Needs ordering guarantees? | No | If a consumer depends on sequence |
| Can fail independently of the Transition? | No | Yes — needs retry and a dead-letter path |
| Safe to run inside the transaction? | Yes | No — dispatch after commit |
| Needs its own State to be recoverable? | No | Yes, if two of them must happen in sequence |
| Examples | counters, computed fields, log rows, in-DB resource release | payments, cash, email, SMS, published events, physical actuators |

## Model / Design

```mermaid
classDiagram
    class Trigger {
        <<interface>>
        +UUID triggerId
        +Instant firedAt
    }
    class Action~C, T~ {
        <<interface>>
        +execute(C, T) void
        +isExternal() boolean
    }
    class InternalAction~C, T~ {
        +execute(C, T) void
    }
    class OutboxAction~C, T~ {
        +String idempotencyKey(C, T)
        +execute(C, T) void
    }
    class StateDefinition~S~ {
        +Action onEntry
        +Action onExit
    }
    Action <|.. InternalAction
    Action <|.. OutboxAction
    StateDefinition --> Action : entry and exit
    Trigger --> Action : supplies payload
```

`isExternal()` is not decoration. The transition engine uses it to decide dispatch: internal Actions execute inline, external ones are enqueued to the outbox. Making the classification part of the type means a new Action cannot be added without answering the question, which is exactly the point — the mistake being prevented is someone writing an email-sending Action that looks internal and gets executed inline inside the transaction.

## Code

The engine's dispatch step is where the internal/external classification becomes behavior. Internal Actions execute inline within the open transaction; external ones are turned into outbox rows and never touched until after commit.

```java
package com.handbook.statemachine.engine;

public interface Action<C, T> {
    void execute(C context, T trigger);
    default boolean isExternal() { return false; }
}

/** An externally visible side effect: it declares an idempotency key instead of executing inline. */
public interface ExternalEffect<C, T> extends Action<C, T> {
    String effectType();
    String idempotencyKey(C context, T trigger);
    JsonNode payload(C context, T trigger);

    @Override default boolean isExternal() { return true; }

    /** Never called by the engine — external effects are dispatched by the outbox reader. */
    @Override default void execute(C context, T trigger) {
        throw new UnsupportedOperationException("External effects are dispatched from the outbox");
    }
}
```

```java
/** Runs after the State change and Transition Log row, inside the same transaction. */
private <C, T> void dispatch(List<Action<C, T>> actions, C context, T trigger, String transitionName) {
    for (Action<C, T> action : actions) {
        if (action.isExternal()) {
            ExternalEffect<C, T> effect = (ExternalEffect<C, T>) action;
            outbox.enqueue(new OutboxRow(
                    contextTypeOf(context), idOf(context), transitionName,
                    effect.effectType(),
                    effect.idempotencyKey(context, trigger),
                    effect.payload(context, trigger)));
        } else {
            action.execute(context, trigger);
        }
    }
}
```

Two properties follow from this shape. `ExternalEffect.execute` throwing rather than being implementable means an external effect physically cannot be run inline by mistake — the classification is enforced by the type rather than by review. And the outbox row is written by `outbox.enqueue` inside the same transaction as the State change, so the intent to charge and the fact of completion commit or roll back together, with the actual provider call happening later from a separate reader that retries on its own schedule.

Ordering of the three attachment points is fixed by the caller:

```java
dispatch(sourceStateDefinition.onExit(), context, trigger, transitionName);
dispatch(transitionDefinition.actions(), context, trigger, transitionName);
dispatch(targetStateDefinition.onEntry(), context, trigger, transitionName);
```

Exit, then edge, then entry — and for a self-Transition where source equals target, the first and third calls are skipped unless the definition explicitly opts in, which is what keeps `insertMoney` from re-firing `HasMoney`'s entry Action on every coin.

## Database

The outbox is what makes "record intent transactionally, dispatch after commit" concrete.

```sql
CREATE TABLE transition_outbox (
    id               BIGSERIAL   PRIMARY KEY,
    context_type     VARCHAR(64) NOT NULL,
    context_id       UUID        NOT NULL,
    transition_name  VARCHAR(96) NOT NULL,
    effect_type      VARCHAR(96) NOT NULL,      -- 'ChargeRider', 'SendReceipt', 'PublishEvent'
    idempotency_key  VARCHAR(200) NOT NULL,
    payload          JSONB       NOT NULL,
    dispatch_status  VARCHAR(16) NOT NULL DEFAULT 'PENDING',  -- PENDING|SENT|FAILED|DEAD
    attempts         INT         NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    dispatched_at    TIMESTAMPTZ,
    CONSTRAINT outbox_idempotency_unique UNIQUE (effect_type, idempotency_key)
);

-- The dispatcher's only query: due, undispatched, oldest first.
CREATE INDEX idx_outbox_due ON transition_outbox (next_attempt_at)
    WHERE dispatch_status = 'PENDING';

-- Ordering per Context, for consumers that require it.
CREATE INDEX idx_outbox_context ON transition_outbox (context_type, context_id, id);
```

Three points. The unique constraint on `(effect_type, idempotency_key)` means enqueuing the same side effect twice — from a retried request that raced past the Guard — fails at insert time, so the duplicate never reaches the provider. `dispatch_status` here is a genuine second, small state machine (`PENDING → SENT`, `PENDING → FAILED → PENDING`, `FAILED → DEAD`), and naming it as such is the honest reading: this table's rows have their own lifecycle. The partial index keeps the dispatcher's hot query narrow even as the table grows, since `SENT` rows dominate volume and are never scanned by it.

Note that the `dispatch_status` column follows the same naming rule as any Context's current-state column — it is a persisted Status, and the richer notion lives in code.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Trigger naming | Past tense (`TripCompleted`) | Imperative (`CompleteTrip`) | Imperative; past tense denotes a fact, which is an output not an input |
| External events as Triggers | Consume directly in domain code | Translate to a domain Trigger at the adapter | Translate; otherwise upstream naming leaks into the model |
| Shared Action across edges | Duplicate on each Transition | Entry/exit Action on the State | Entry/exit; the duplicate version breaks when the sixth edge is added |
| External side effect timing | Inline inside the transaction | Outbox row inside, dispatch after commit | Outbox; inline couples State changes to third-party availability |
| Action failure | Propagate and fail the Transition | Transition stands; the effect retries | Transition stands — it already committed; failing the caller is a lie |
| Two irreversible effects in one Transition | One Transition, two effects | Split with an intermediate State | Split; the intermediate State is what makes partial completion recoverable |
| Idempotency key source | Generated per attempt | Derived from Context + Transition + Trigger id | Derived; a per-attempt key makes retries indistinguishable from new work |
| Guard-like checks in Actions | Allowed as a safety net | Forbidden; all conditions in Guards | Forbidden; an Action cannot veto what already committed |

The Action-failure row is the one teams get wrong most often. Returning 500 to the caller because the receipt email failed tells the client the Trip did not complete, so the client retries, and now the Guard rejects a legal-looking request from a client that has been misinformed. The Trip completed; the receipt is a separate, retryable obligation, and the API should say so.

## Interview Angle

- Being able to state the three-way distinction crisply — Trigger requests, Action consequences, side effect escapes the process — is a fast senior signal, because most candidates use "event" for all three.
- "What happens if the email fails after the order ships?" is the standard probe. The answer is that the Transition already committed, the effect is a separate retryable obligation recorded in an outbox, and the caller is not told the Transition failed.
- Volunteering the outbox pattern when asked how a State change and an event publish stay consistent answers the dual-write question directly, which is usually the intended follow-up.
- Splitting a Transition that contains two irreversible effects into two Transitions with a State between them (dispense, then return change) is an unusually strong answer to "what if it crashes halfway" — it shows that State topology is being used as a recovery mechanism.
- A common wrong answer puts a condition check inside an Action ("if the card declines, set status back to PENDING"). That is a Guard evaluated too late, and it means the State machine moved forward on a Transition it should have refused.

## Key Takeaways

- A Trigger requests and may be refused; an Action runs because a Transition already succeeded and cannot veto; a side effect is an Action whose consequence escapes the process.
- Triggers are imperative and present-tense and carry `triggerId` for deduplication and `firedAt` so Guards stay pure; incoming past-tense events are translated to Triggers at the boundary.
- Entry and exit Actions exist so behavior shared by all edges into or out of a State is written once and applies automatically to edges added later.
- Internal Actions commit with the transaction; external side effects are recorded as outbox intent inside the transaction and dispatched after commit.
- Every external side effect needs an idempotency key derived from Context, Transition, and Trigger id — never from the attempt.
- A Transition containing two irreversible external effects should be split with a State between them, so partial completion is a recoverable position rather than lost.
- Next: [Domain Boundaries](../08-domain-boundaries/README.md) asks when a system is *not* a state machine problem, and when reaching for this machinery is overkill.
