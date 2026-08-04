# State Pattern

> Part II modeled lifecycles as enums with guarded transitions. The State pattern is what to reach for when that guard logic outgrows a simple `if` check.

**Depends on:** [Part II — State Machines](../../part-2-domain-model/12-state-machines/README.md), [Strategy Pattern](../01-strategy-pattern/README.md)
**Used by:** Part VI case studies

## Core Idea

The State pattern represents an object's current state as an object itself (implementing a common interface), delegating state-specific behavior to that object rather than branching on an enum everywhere the behavior differs. Part II's `Reservation` used a simple enum with guard checks in each method — perfectly adequate for its actual complexity. This chapter is about recognizing when that simplicity stops being adequate, and how to evolve to State without a rewrite.

## Concept

### When an enum-with-guards is enough, and when it isn't

```java
// Enum-with-guards — Part II's approach, fine while transition logic stays simple
public void confirm() {
    if (status != ReservationStatus.PAID) throw new InvalidReservationStateException(status);
    this.status = ReservationStatus.CONFIRMED;
}
```

This breaks down when different states need genuinely different *behavior* for the same method, not just a different validity check — e.g., `cancel()` needs to compute a different refund percentage depending on current state (Chapter 1's `TieredByTimeToWindowPolicy` handles time-based tiers, but what if the *fee structure itself* differs structurally between `HELD` and `CONFIRMED`, not just its parameters). At that point, each state becomes its own class implementing shared behavior differently, and the aggregate delegates to whichever state object it currently holds.

### The pattern

```mermaid
classDiagram
    class Reservation {
        -ReservationState state
        +cancel()
        +confirm()
    }
    class ReservationState {
        <<interface>>
        +cancel(Reservation) CancellationResult
        +confirm(Reservation)
    }
    class HeldState
    class ConfirmedState
    class FulfilledState
    ReservationState <|.. HeldState
    ReservationState <|.. ConfirmedState
    ReservationState <|.. FulfilledState
    Reservation --> ReservationState
```

```java
public interface ReservationState {
    CancellationResult cancel(Reservation reservation);
    void confirm(Reservation reservation);
}

public class HeldState implements ReservationState {
    public CancellationResult cancel(Reservation reservation) {
        reservation.transitionTo(new CancelledState());
        return CancellationResult.noFee();   // holds cancel free, no payment was ever taken
    }
    public void confirm(Reservation reservation) {
        throw new InvalidReservationStateException("Cannot confirm before payment");
    }
}

public class ConfirmedState implements ReservationState {
    public CancellationResult cancel(Reservation reservation) {
        reservation.transitionTo(new CancelledState());
        return CancellationResult.withFee(reservation.cancellationFeePolicy().computeFee(reservation, Instant.now()));
    }
    public void confirm(Reservation reservation) {
        throw new InvalidReservationStateException("Already confirmed");
    }
}

public class Reservation {
    private ReservationState state = new HeldState();
    public CancellationResult cancel() { return state.cancel(this); }
    void transitionTo(ReservationState newState) { this.state = newState; }
}
```

Each state class only implements the behavior relevant to leaving that state — `HeldState.cancel()` and `ConfirmedState.cancel()` do genuinely different things, and neither needs an `if (status == ...)` check, because the object itself only exists while the aggregate is in that state.

### Relationship to the enum approach

The enum-with-guards approach from Part II is not wrong — it's the correct starting point, and most of this book's entities never need to graduate beyond it. State pattern is the answer to a specific symptom: guard-based methods that have grown multiple branches internally, each doing meaningfully different work, repeated across several methods for the same set of states. If only one method (`cancel`) has this complexity and the rest remain simple, consider keeping the enum and only extracting a strategy (Chapter 1) for that one method's fee computation — full State pattern adoption is a larger structural commitment that should be justified by breadth of affected behavior, not just one complex method.

## Tradeoffs

| | Enum + guards (Part II default) | State pattern |
|---|---|---|
| Simplicity | Higher | Lower — more classes, more indirection |
| Scales to many state-dependent behaviors | Poorly — branches accumulate across methods | Well — each state class is self-contained |
| Debuggability | Easy to see all transitions in one enum | Requires navigating multiple classes |
| Recommendation | Default | Adopt only when guard-based branching has genuinely outgrown a single switch/if per method, across multiple methods |

## Interview Angle

- If asked to model Reservation's lifecycle, starting with the simpler enum-with-guards approach and explicitly stating "I'd migrate to the State pattern if state-specific behavior grows beyond simple guards" demonstrates judgment about when complexity is actually justified — more valuable than reflexively drawing the full State pattern UML from the start.
- A common overreach: introducing State pattern for a lifecycle with only two or three states and trivial transition logic — this is over-engineering relative to the actual complexity, and a good interviewer will probe on whether the complexity is earned.

## Key Takeaways

- State pattern represents each lifecycle state as its own class implementing shared behavior differently, replacing branching logic spread across multiple methods.
- Part II's enum-with-guards approach is the correct default; State pattern is justified specifically when state-dependent behavior has grown complex across multiple methods, not just one.
- The two approaches aren't mutually exclusive with Strategy (Chapter 1) — a single complex method's variation can often be extracted as a Strategy without adopting full State pattern for the whole aggregate.
- Next: [Factory Pattern](../03-factory-pattern/README.md) covers constructing the right Resource/Allocation/Strategy variant based on domain-specific configuration.
