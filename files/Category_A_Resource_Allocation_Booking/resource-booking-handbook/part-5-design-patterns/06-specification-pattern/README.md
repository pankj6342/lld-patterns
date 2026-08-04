# Specification Pattern

> Eligibility and constraint logic (promotion eligibility, allocation filters) tends to accumulate `&&`-chained conditionals. Specification gives it a composable shape.

**Depends on:** [Part II — Promotion and Addon](../../part-2-domain-model/10-promotion-and-addon/README.md), [Part III — Scheduling](../../part-3-architecture/05-scheduling/README.md)
**Used by:** Part VI case studies

## Core Idea

The Specification pattern represents a business rule or eligibility check as an object with a single `isSatisfiedBy(candidate)` method, and — critically — makes specifications combinable via `and`/`or`/`not`. This directly targets a recurring shape in booking systems: "is this promotion applicable to this customer AND this reservation total is above $50 AND it's not a blackout date" — logic that starts simple and accumulates conditions over a system's lifetime.

## Concept

### The problem it solves

Part I, Chapter 7's [scheduler eligibility filter](../../part-3-architecture/05-scheduling/README.md) ("which units are eligible for this reservation item") and Part II, Chapter 10's [promotion eligibility check](../../part-2-domain-model/10-promotion-and-addon/README.md) are both instances of the same underlying need: a predicate over a domain object that needs to be testable in isolation, combinable with other predicates, and reusable across different contexts (the same "is this a blackout date" check might gate both promotion eligibility and standard booking availability).

### The pattern

```java
public interface Specification<T> {
    boolean isSatisfiedBy(T candidate);

    default Specification<T> and(Specification<T> other) {
        return candidate -> this.isSatisfiedBy(candidate) && other.isSatisfiedBy(candidate);
    }
    default Specification<T> or(Specification<T> other) {
        return candidate -> this.isSatisfiedBy(candidate) || other.isSatisfiedBy(candidate);
    }
    default Specification<T> negate() {
        return candidate -> !this.isSatisfiedBy(candidate);
    }
}
```

```java
public class MinimumSpendSpecification implements Specification<Reservation> {
    private final Money minimum;
    public boolean isSatisfiedBy(Reservation r) { return r.totalPrice().isGreaterOrEqual(minimum); }
}

public class NotBlackoutDateSpecification implements Specification<Reservation> {
    private final Set<LocalDate> blackoutDates;
    public boolean isSatisfiedBy(Reservation r) { return !blackoutDates.contains(r.window().start().toLocalDate()); }
}

// Composed at the point of use, without a new class for every combination
Specification<Reservation> promoEligibility =
    new MinimumSpendSpecification(Money.of(50))
        .and(new NotBlackoutDateSpecification(blackoutDates));

boolean eligible = promoEligibility.isSatisfiedBy(reservation);
```

The combinability is the point: without it, "minimum spend AND not blackout" and "minimum spend AND not blackout AND first-time customer" would each need their own bespoke, duplicated conditional method — Specification lets these be built compositionally from small, independently-testable pieces.

### Applying it to Chapter 5's scheduler filter step

The "filter" stage of [Part III's filter-score-bind scheduling algorithm](../../part-3-architecture/05-scheduling/README.md) is exactly a Specification applied to candidate resource units:

```java
Specification<Resource> eligibleForBooking =
    new IsActiveSpecification()
        .and(new MatchesCategorySpecification(categoryId))
        .and(new NoOverlappingAllocationSpecification(requestedWindow));

List<Resource> eligible = allUnits.stream()
    .filter(eligibleForBooking::isSatisfiedBy)
    .toList();
```

Each individual specification is independently unit-testable, and the combination reads almost like a plain-language description of the eligibility rule — a real readability benefit, not just a structural one.

## Where NOT to use Specification

For a single, simple, rarely-changing condition (e.g., "is the reservation status CONFIRMED"), a plain boolean method or a direct field check is clearer than wrapping it in a `Specification` object — the pattern earns its place when conditions are numerous, need independent testing, or need runtime composition (e.g., building a filter dynamically from a set of admin-configured rules).

## Tradeoffs

| | Inline boolean conditions | Specification objects |
|---|---|---|
| Simplicity for 1-2 conditions | Higher | Unnecessary overhead |
| Composability | Requires new methods for new combinations | Combine existing specifications with `and`/`or`/`not`, no new code |
| Testability | Coupled to the method containing the logic | Each specification independently unit-testable |
| Best fit | Simple, stable, rarely-combined checks | Eligibility rules that grow, combine, or need to be configured dynamically |

## Interview Angle

- "How would you implement promo code eligibility rules that combine multiple conditions?" — naming Specification and showing the `and`/`or` composability is a strong, precise answer that goes beyond "I'd write an if statement."
- Connecting this pattern explicitly to the scheduler's filter stage from Part III demonstrates that the pattern isn't just for promotions — it's a general shape recognized across the book's earlier material.

## Key Takeaways

- Specification represents a business rule as a composable object (`isSatisfiedBy`), combinable via `and`/`or`/`not` — directly targeting the "conditions accumulate over time" problem common to eligibility logic in booking systems.
- Promotion eligibility (Part II) and the scheduler's filter stage (Part III) are both concrete instances of this same underlying shape.
- Each individual specification is independently unit-testable, which plain conditional chains are not.
- Skip this pattern for simple, rarely-combined, stable conditions — it earns its place only once eligibility logic grows or needs runtime composition.
- Next: [Repository Pattern](../07-repository-pattern/README.md) covers the persistence abstraction that's been assumed since Part III, Chapter 1.
