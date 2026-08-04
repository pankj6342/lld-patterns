# Strategy Pattern

> Already used twice, silently, in Part II (Allocation timing) and Part III (Scheduling). This chapter names the pattern and gives it a precise home.

**Depends on:** [Part II — Allocation](../../part-2-domain-model/04-allocation/README.md), [Part III — Scheduling](../../part-3-architecture/05-scheduling/README.md)
**Used by:** [State Pattern](../02-state-pattern/README.md), Part VI case studies

## Core Idea

The Strategy pattern encapsulates an interchangeable algorithm behind a common interface, letting the algorithm vary independently of the code that uses it. In booking systems, this is the correct shape for anything with more than one valid *way* to make the same kind of decision: pricing, allocation-unit-selection, scheduling policy, and cancellation-fee calculation are all strategies, not `if/else` chains.

## Concept

### Why this pattern specifically fits booking systems so often

Booking systems accumulate business-rule variants constantly: different pricing models per resource category, different allocation policies per operational context (first-fit for a corporate meeting room tool, bin-packing for cloud VM placement), different cancellation-fee schedules per fare class. An `if (resourceType == X) { ... } else if (resourceType == Y) { ... }` chain handling all of these in one method grows without bound and violates the open/closed principle — adding a new fare class shouldn't require editing a method that already handles five others. Strategy fixes this by making each variant its own class, selected at runtime.

### Where it already appeared in this book

| Prior chapter | Strategy interface | Implementations |
|---|---|---|
| Part II, Ch. 4 (Allocation) | `AllocationStrategy` | `ImmediateAllocationStrategy`, `DeferredAllocationStrategy` |
| Part III, Ch. 5 (Scheduling) | `SchedulingPolicy` | `FirstFitPolicy`, `LeastLoadedPolicy` |
| Part II, Ch. 10 (Promotion) | `PromotionRule` | `PercentageOffPromotion`, future BOGO/tiered implementations |

Recognizing this recurring shape is the entire point of teaching the pattern after the problems, not before — a reader who has seen three independent instances of "an interface with swappable implementations chosen at runtime" now has a name and a general template for the fourth, fifth, and Nth instance they'll encounter designing their own system.

## Model / Design

```java
public interface CancellationFeePolicy {
    Money computeFee(Reservation reservation, Instant cancelledAt);
}

public class FlatFeePolicy implements CancellationFeePolicy {
    private final Money fee;
    public Money computeFee(Reservation reservation, Instant cancelledAt) { return fee; }
}

public class TieredByTimeToWindowPolicy implements CancellationFeePolicy {
    public Money computeFee(Reservation reservation, Instant cancelledAt) {
        Duration untilWindow = Duration.between(cancelledAt, reservation.window().start());
        if (untilWindow.toHours() > 48) return Money.ZERO;
        if (untilWindow.toHours() > 24) return reservation.totalPrice().multiply(0.5);
        return reservation.totalPrice();  // full charge, too close to the window
    }
}

public class Reservation {
    public Money cancel(CancellationFeePolicy feePolicy, Instant now) {
        Money fee = feePolicy.computeFee(this, now);
        this.status = ReservationStatus.CANCELLED;
        return fee;
    }
}
```

Selection of which strategy to use is typically a configuration or resource-category-attribute lookup (e.g., a `cancellationPolicyType` field on the resource category), resolved via a small factory (next chapter) rather than hardcoded — the two patterns pair naturally.

## Where NOT to use Strategy

If there is genuinely only one implementation and no credible near-term need for a second, introducing a `Strategy` interface is premature abstraction — it adds indirection with no current benefit. The pattern earns its cost when there are at least two real variants *now*, or the variance is an explicit, named requirement (e.g., "pricing must be pluggable per resource category" stated in the requirements). Speculative "might need it someday" is not sufficient justification — YAGNI applies here as much as anywhere.

## Tradeoffs

| | Strategy pattern | Conditional branching (`if/else` or `switch`) |
|---|---|---|
| Extensibility | New variant = new class, no existing code touched | New variant = editing an existing method, risk of regressions |
| Readability for 2-3 stable variants | Slight overhead | Often simpler and more direct |
| Readability for 5+ evolving variants | Much clearer | Becomes an unmaintainable branch tree |

## Interview Angle

- When a design naturally has "different ways to do X depending on Y," naming Strategy explicitly and sketching the interface is a fast, clean way to show pattern fluency applied to a real problem, not recited from memory.
- A good self-correction to demonstrate: if asked to design pricing and you start with an `if/else` chain, catch yourself and refactor to Strategy live — this reads better than getting it right immediately with no visible reasoning.

## Key Takeaways

- Strategy encapsulates interchangeable algorithms behind one interface, selected at runtime — it directly replaces branching logic that would otherwise grow unboundedly.
- This book has already used it three times before naming it: Allocation timing, Scheduling policy, Promotion rules — recognizing the shared shape is the actual skill, not memorizing the UML diagram.
- Don't introduce Strategy for a single, stable implementation with no near-term second variant — that's premature abstraction.
- Next: [State Pattern](../02-state-pattern/README.md) covers the pattern behind Part II, Chapter 12's state machines.
