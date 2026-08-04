# Decorator Pattern

> Layering caching, logging, or fee adjustments around a core implementation without modifying it — the pattern behind Part III's `CachedAvailabilityReader`.

**Depends on:** [Part II — Availability Entity](../../part-2-domain-model/07-availability-entity/README.md), [Part III — Caching](../../part-3-architecture/09-caching/README.md)
**Used by:** Part VI case studies

## Core Idea

Decorator wraps an object with the same interface, adding behavior before or after delegating to the wrapped object — without the wrapped object knowing it's been wrapped, and without subclassing. Part III's `CachedAvailabilityReader`, which wraps an `AuthoritativeAvailabilityReader`-shaped fallback, is already this pattern, unnamed; this chapter names it and generalizes it to other cross-cutting concerns booking systems accumulate — logging, metrics, and fee/discount stacking.

## Concept

### Revisiting the cache reader as a Decorator

```java
public interface AvailabilityReader {
    AvailabilityView read(ResourceCategoryId categoryId, TimeWindow window);
}

public class CachingAvailabilityReaderDecorator implements AvailabilityReader {
    private final AvailabilityReader delegate;   // the wrapped reader
    private final Cache cache;

    public AvailabilityView read(ResourceCategoryId categoryId, TimeWindow window) {
        String key = cacheKey(categoryId, window);
        AvailabilityView cached = cache.get(key);
        if (cached != null) return cached;
        AvailabilityView fresh = delegate.read(categoryId, window);   // delegate does the real work
        cache.put(key, fresh);
        return fresh;
    }
}
```

`CachingAvailabilityReaderDecorator` implements the same `AvailabilityReader` interface it wraps — callers can't tell (and don't need to) whether they're holding a plain reader or a decorated one. This is precisely why Part III, Chapter 9 could introduce caching as a pure addition without any change to code that already depended on `AvailabilityReader`.

### Stacking decorators

Because a decorator both implements and wraps the same interface, decorators compose:

```java
AvailabilityReader reader = new MetricsRecordingDecorator(
    new CachingAvailabilityReaderDecorator(
        new AuthoritativeAvailabilityReader(inventoryRepository)));
```

Each layer adds one cross-cutting concern (metrics, then caching) around the core implementation, and any layer can be added, removed, or reordered without touching the others — a direct structural benefit over baking caching and metrics logic directly into `AuthoritativeAvailabilityReader` itself, which would couple unrelated concerns into one class.

### Applying Decorator to fee/discount stacking

Multiple discounts or fees sometimes need to apply in sequence to a price (a promotion, then a loyalty discount, then a service fee) — Decorator models this naturally as a chain, each layer adjusting the price before or after delegating:

```java
public interface PriceCalculator {
    Money calculate(Reservation reservation);
}

public class PromotionDiscountDecorator implements PriceCalculator {
    private final PriceCalculator delegate;
    private final PromotionRule promotion;

    public Money calculate(Reservation reservation) {
        Money base = delegate.calculate(reservation);
        return base.subtract(promotion.computeDiscount(reservation));
    }
}
```

## Where NOT to use Decorator

If there's only ever one fixed combination of cross-cutting concerns (always cache, always log, never independently toggled), a single class implementing all of them directly is simpler than a stack of single-purpose decorators — Decorator's value is specifically in independent composability; if that flexibility is never exercised, the indirection is unearned.

## Tradeoffs

| | Baking concerns directly into the core class | Decorator stack |
|---|---|---|
| Simplicity for one fixed combination | Higher | Unneeded overhead |
| Independent toggling of concerns (cache on/off, metrics on/off) | Requires conditional logic inside the core class | Add/remove a decorator layer, no core class changes |
| Testability | Core class tests entangled with cross-cutting concerns | Each decorator and the core independently testable |

## Interview Angle

- Recognizing that the cached/authoritative availability reader split from earlier in the book is literally a Decorator, when asked to name design patterns used in the design, is a strong, connective answer rather than treating patterns as a separate checklist to recite.
- "How would you add request logging without touching existing service code?" is a direct Decorator probe — the expected answer wraps the existing interface rather than modifying the implementation.

## Key Takeaways

- Decorator wraps an object behind the same interface, adding behavior before/after delegating — this is exactly the shape of Part III's `CachedAvailabilityReader` around the authoritative reader.
- Decorators compose: stacking caching, metrics, and logging as independent layers avoids entangling unrelated cross-cutting concerns into one class.
- The same shape applies cleanly to sequential fee/discount stacking on a price calculation.
- Skip Decorator when there's only one fixed, never-independently-toggled combination of concerns — a single class is simpler there.
- Next: [Template Method Pattern](../10-template-method-pattern/README.md) closes Part V with the pattern for sharing a fixed algorithm skeleton across variant implementations, like the different case studies in Part VI will each need for their booking flow.
