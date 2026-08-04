# Builder Pattern

> Constructing a multi-item Reservation, with optional addons and promotions, cleanly — without a constructor that takes twelve parameters.

**Depends on:** [Part II — Reservation Item](../../part-2-domain-model/03-reservation-item/README.md), [Part II — Promotion and Addon](../../part-2-domain-model/10-promotion-and-addon/README.md)
**Used by:** Part VI case studies

## Core Idea

Builder separates the construction of a complex object from its representation, allowing the object to be assembled step by step and validated only once fully specified. A Reservation with multiple line items, an optional promotion code, and optional addons is exactly the kind of object that becomes unwieldy to construct via a single large constructor or a mutable setter-heavy object with no validation boundary.

## Concept

### The problem with a naive constructor

```java
// Unworkable once optional parameters accumulate
new Reservation(customerId, window, items, promotionCode, addons, specialRequests, ...);
```

Adding a new optional field means changing every call site, or resorting to telescoping constructor overloads — both are maintenance hazards. A mutable object with public setters and no enforced construction order avoids that specific problem but introduces a worse one: nothing prevents code from holding a half-built, invalid `Reservation` and passing it around before it's actually complete.

### The pattern

```java
public class ReservationBuilder {
    private final CustomerId customerId;
    private final TimeWindow window;
    private final List<ReservationItem> items = new ArrayList<>();
    private PromotionCode promotionCode;
    private final List<Addon> addons = new ArrayList<>();

    public ReservationBuilder(CustomerId customerId, TimeWindow window) {
        this.customerId = customerId;
        this.window = window;
    }

    public ReservationBuilder addItem(ResourceCategoryId categoryId, int quantity, Money unitPrice) {
        items.add(new ReservationItem(ReservationItemId.generate(), categoryId, quantity, unitPrice, window));
        return this;
    }

    public ReservationBuilder withPromotion(PromotionCode code) {
        this.promotionCode = code;
        return this;
    }

    public ReservationBuilder withAddon(Addon addon) {
        addons.add(addon);
        return this;
    }

    public Reservation build() {
        if (items.isEmpty()) throw new IllegalStateException("Reservation must have at least one item");
        Reservation reservation = Reservation.createHold(customerId, window, HOLD_TTL);
        items.forEach(reservation::addItem);
        addons.forEach(a -> reservation.addItem(a.toReservationItem(reservation.id())));
        if (promotionCode != null) reservation.applyPromotion(promotionCode);
        return reservation;
    }
}
```

```java
Reservation reservation = new ReservationBuilder(customerId, window)
    .addItem(kingRoomCategoryId, 1, Money.of(180))
    .withAddon(breakfastAddon)
    .withPromotion(PromotionCode.of("SUMMER20"))
    .build();
```

The `build()` method is the single validation checkpoint — no partially-valid `Reservation` is ever observable outside the builder, and the fluent chain reads clearly regardless of how many optional pieces are included.

### Builder vs. Factory (Chapter 3) — when each applies

Factory decides *which type* to construct based on input (Chapter 3's `ResourceFactory` choosing between `IdentitySpecificResource` and `FungibleResourceCategory`). Builder assembles *one* complex object step by step, regardless of type variation. They compose naturally: a factory might internally use a builder to assemble the object it returns, once construction itself is complex enough to warrant one.

## Where NOT to use Builder

For a `ReservationItem` — an immutable record with three or four required fields, no optional pieces, no validation beyond what a constructor can express directly (Part II, Chapter 3) — a builder is unwarranted ceremony. Builder earns its place specifically when a constructor would otherwise need many parameters, several of them optional, with real validation that should only run once the whole object is assembled.

## Tradeoffs

| | Large constructor / telescoping overloads | Mutable setters, no validation boundary | Builder |
|---|---|---|---|
| Readability at call sites with many optional params | Poor | Moderate | Good — fluent, self-documenting |
| Guarantees against partially-invalid objects | Yes, but unwieldy | No | Yes, enforced at `build()` |
| Best fit | Few, mostly-required parameters | Never really the right choice for domain objects | Many optional parameters, meaningful assembly-time validation |

## Interview Angle

- "How would you construct a reservation with multiple items and an optional promo code?" — demonstrating a fluent builder with a validating `build()` step is a clean, concrete answer that also implicitly shows awareness of keeping domain objects always-valid (never observable half-constructed).
- A good detail to mention: the builder's `build()` method is where cross-field validation belongs (e.g., "at least one item required") — this is a natural, single checkpoint that a bare constructor with many parameters doesn't provide as cleanly once assembly has multiple steps.

## Key Takeaways

- Builder assembles complex objects step by step, deferring validation to a single `build()` checkpoint — appropriate specifically when many optional fields would otherwise bloat a constructor or require unsafe mutable setters.
- It composes naturally with Factory: Factory picks the type, Builder assembles the details.
- Skip Builder for simple, few-field, fully-required-parameter objects like `ReservationItem` — a direct constructor is clearer there.
- Next: [Decorator Pattern](../09-decorator-pattern/README.md) covers layering optional behavior (like logging, caching, or fee calculation) around a core object without modifying it.
