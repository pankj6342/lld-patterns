# Promotion and Addon

> Two different concerns that both "attach" to a reservation from the outside — discounts and extras — modeled distinctly because they behave differently.

**Depends on:** [Reservation Item](../03-reservation-item/README.md), [Invoice](../09-invoice/README.md)
**Used by:** Part VI case studies (hotel, flight, movie)

## Core Idea

A Promotion reduces price; an Addon adds a new purchasable thing to a reservation (extra baggage, breakfast package, insurance). They're often lumped together as "extras" in casual design, but they have different lifecycles and different validation rules, and conflating them causes real bugs — a promotion needs eligibility/expiry validation and must never itself consume inventory, while an addon frequently *does* consume its own inventory (a limited number of breakfast slots) and needs its own availability check.

## Concept

### Promotion

A Promotion is a rule that produces a discount when applied to a Reservation/Invoice: a percentage off, a fixed amount off, or a buy-one-get-one structure. It has an eligibility window, usage limits (per customer, globally), and a validation step that must run at the moment of application — not just at display time — because promotions can expire or exhaust their usage cap between when a customer sees an offer and when they check out.

### Addon

An Addon is a separate purchasable item attached to a Reservation — it has its own price and, frequently, its own inventory (limited breakfast slots, limited extra-legroom seats). An Addon is modeled as producing its own `ReservationItem`/`InvoiceLineItem`, not as a property of an existing one, because it needs independent availability checking and independent cancellation handling (cancelling the addon shouldn't require cancelling the whole reservation).

```mermaid
classDiagram
    class Promotion {
        +PromotionId id
        +DiscountType type
        +BigDecimal value
        +Instant validFrom
        +Instant validUntil
        +int usageLimit
        +apply(Invoice) Money
    }
    class Addon {
        +AddonId id
        +ResourceCategoryId inventoryCategoryId
        +Money price
        +toReservationItem() ReservationItem
    }
    Promotion ..> Invoice : reduces total
    Addon ..> ReservationItem : produces
```

## Model / Design

```java
public interface PromotionRule {
    Money computeDiscount(Invoice invoice);
    boolean isEligible(CustomerId customerId, Instant now);
}

public class PercentageOffPromotion implements PromotionRule {
    private final BigDecimal percentage;
    private final Instant validFrom;
    private final Instant validUntil;

    public Money computeDiscount(Invoice invoice) {
        return invoice.subtotal().multiply(percentage);
    }

    public boolean isEligible(CustomerId customerId, Instant now) {
        return !now.isBefore(validFrom) && !now.isAfter(validUntil);
    }
}

public class Addon {
    private final AddonId id;
    private final ResourceCategoryId inventoryCategoryId; // addon may have its own inventory
    private final Money price;

    public ReservationItem toReservationItem(ReservationId reservationId) {
        return new ReservationItem(ReservationItemId.generate(), reservationId,
                                    inventoryCategoryId, 1, price, null);
    }
}
```

`PromotionRule` as an interface is a direct application of the Strategy pattern ([Part V, Chapter 1](../../part-5-design-patterns/01-strategy-pattern/README.md)) — new discount structures (BOGO, tiered) are added as new implementations without touching Invoice or Reservation.

## Database

```sql
CREATE TABLE promotions (
    id            UUID PRIMARY KEY,
    code          VARCHAR(32) UNIQUE,
    discount_type VARCHAR(16) NOT NULL,   -- 'PERCENTAGE', 'FIXED_AMOUNT'
    value         NUMERIC(12,4) NOT NULL,
    valid_from    TIMESTAMPTZ NOT NULL,
    valid_until   TIMESTAMPTZ NOT NULL,
    usage_limit   INT,
    usage_count   INT NOT NULL DEFAULT 0
);

CREATE TABLE addons (
    id                     UUID PRIMARY KEY,
    name                   VARCHAR(255) NOT NULL,
    price                  NUMERIC(12,2) NOT NULL,
    inventory_category_id  UUID REFERENCES resources(id)  -- null if addon has unlimited "inventory"
);

CREATE TABLE reservation_promotions (
    reservation_id  UUID NOT NULL REFERENCES reservations(id),
    promotion_id    UUID NOT NULL REFERENCES promotions(id),
    applied_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (reservation_id, promotion_id)
);
```

`usage_count` on `promotions`, incremented atomically on application (with a `WHERE usage_count < usage_limit` guard, mirroring the inventory-commit pattern from Chapter 5), prevents a promotion from being oversubscribed under concurrent use — the same defense-in-depth discipline as capacity management, applied to discount eligibility.

## Common Mistakes

- **Applying a promotion's discount at display time and trusting it at checkout** without revalidating eligibility/usage-limit at the moment of application — a classic race/staleness bug when a promotion is close to its usage cap.
- **Modeling an Addon as a boolean flag or JSON blob on Reservation** rather than as its own line item — breaks the moment the addon has its own price change history, its own inventory, or needs independent cancellation.
- **Letting a Promotion consume inventory directly** — a promotion should only affect price; if a promotional *offer* is capacity-limited (e.g., "first 100 bookings get 20% off"), that's modeled as a usage limit on the Promotion, not as inventory in the Resource/Inventory sense.

## Tradeoffs

| Decision | Promotion as a rule object, validated at application time | Promotion as a precomputed discount amount, cached from earlier display |
|---|---|---|
| Correctness | Robust to expiry/exhaustion races | Vulnerable to staleness between display and checkout |
| Recommendation | Always revalidate at application time — display-time computation is only ever a preview |

## Interview Angle

- "How would you implement a promo code system?" — a strong answer separates Promotion (discount rule + eligibility) from Addon (purchasable extra) immediately, rather than treating "extras" as one undifferentiated bucket.
- A good proactive point to raise: promo codes need atomic usage-limit enforcement under concurrency, exactly analogous to inventory — naming this connection shows the same mental model is being reused, which is the entire point of this book.

## Key Takeaways

- Promotion reduces price and needs eligibility/usage-limit validation at application time, not display time; it never itself represents bookable inventory.
- Addon is a separate purchasable item with its own price and potentially its own inventory — model it as producing its own ReservationItem, not as a flag.
- Usage-limit enforcement on promotions should be atomic and guarded, using the same pattern as inventory commit.
- Next: [Payment](../11-payment/README.md) covers how Invoice balances actually get settled.
