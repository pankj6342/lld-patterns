# Reservation Item

> Why does a Reservation need a separate line-item entity instead of just quantity/category fields on itself?

**Depends on:** [Reservation](../02-reservation/README.md)
**Used by:** [Invoice](../09-invoice/README.md), [Promotion and Addon](../10-promotion-and-addon/README.md)

## Core Idea

A ReservationItem represents one line of a (possibly multi-line) reservation: a category, a quantity, and a price at the time of booking. It exists as a separate entity because real bookings are frequently not single-line — a family books 4 movie seats across 2 price tiers, a hotel stay includes room nights plus an addon (breakfast package), a flight booking includes multiple passengers with different fare classes. Modeling this as fields on Reservation itself works only for the trivial single-line case and breaks the moment a second line item appears.

## Responsibilities

ReservationItem owns: the resource category it refers to, the quantity, and the price *locked in at the time of booking* (not a live reference to current pricing — prices must not silently change on an existing reservation if the pricing table updates later). It does not own allocation (a `ReservationItem` may correspond to zero, one, or many `Allocation` records depending on quantity) and does not own payment status (that's aggregated at the Reservation or Invoice level).

## Fields

| Field | Type | Notes |
|---|---|---|
| `id` | `ReservationItemId` | |
| `reservationId` | `ReservationId` | Owning aggregate |
| `categoryId` | `ResourceCategoryId` | What kind of resource this line represents |
| `quantity` | `int` | e.g., 4 seats, 2 room-nights |
| `unitPriceAtBooking` | `Money` | Snapshotted, immutable after creation |
| `itemWindow` | `TimeWindow`, nullable | Only needed if items within one reservation have different date ranges |

## Relationships

```mermaid
erDiagram
    RESERVATION ||--o{ RESERVATION_ITEM : owns
    RESERVATION_ITEM ||--o{ ALLOCATION : "may produce 0..N"
```

One `ReservationItem` with `quantity = 4` may eventually correspond to four separate `Allocation` records (four specific seats), or to a single `Allocation` record representing a block (a whole conference room booked as one unit) — this is domain-specific and decided by the Allocation context, not dictated by ReservationItem.

## Model / Design

```java
public record ReservationItem(
    ReservationItemId id,
    ReservationId reservationId,
    ResourceCategoryId categoryId,
    int quantity,
    Money unitPriceAtBooking,
    TimeWindow itemWindow   // nullable if it matches the parent Reservation's window
) {
    public Money subtotal() {
        return unitPriceAtBooking.multiply(quantity);
    }
}
```

Modeled as an immutable `record` deliberately: once created, a line item's price and quantity should not silently mutate. Changing a reservation (adding/removing a seat) is modeled as removing one `ReservationItem` and adding a new one, not mutating quantity in place — this preserves a clean audit trail and avoids ambiguous partial-update states.

## Database

```sql
CREATE TABLE reservation_items (
    id                    UUID PRIMARY KEY,
    reservation_id        UUID NOT NULL REFERENCES reservations(id) ON DELETE CASCADE,
    category_id           UUID NOT NULL,
    quantity              INT NOT NULL CHECK (quantity > 0),
    unit_price_at_booking NUMERIC(12,2) NOT NULL,
    window_start          TIMESTAMPTZ,
    window_end            TIMESTAMPTZ,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_reservation_items_reservation ON reservation_items(reservation_id);
```

`unit_price_at_booking` is intentionally denormalized (a copy of the price, not a foreign key to a live pricing table) — this is the correct normalization decision here, not an oversight: reservations must remain accurate historical records even as pricing changes.

## Common Mistakes

- **Referencing the live pricing table instead of snapshotting the price** — causes historical reservations to silently change price when the pricing catalog is updated, which is both a correctness bug and, in regulated domains (airlines), a compliance problem.
- **Mutating quantity in place for changes** — loses the audit trail of what was actually booked and when it changed; prefer remove-and-add.
- **Conflating ReservationItem with Allocation** — a common shortcut in simple systems that breaks the moment quantity > 1 needs distinct unit assignment (4 seats need 4 different seat numbers, not one blob).

## Tradeoffs

| Decision | Single item per reservation (no separate entity) | Explicit ReservationItem entity |
|---|---|---|
| When acceptable | System never has multi-line bookings (rare) | Default for anything beyond the most trivial case |
| Cost | None if truly single-line forever | One extra table/entity, marginal complexity |

In practice, almost every real system ends up needing multi-line reservations eventually (addons, multiple passengers, multiple room types in one stay) — defaulting to a ReservationItem entity from the start avoids a painful later migration.

## Interview Angle

- "What if the customer books 2 different seat categories in one transaction?" is a direct probe for whether you've modeled ReservationItem separately from Reservation. Answering "I'd add another row to reservations" is the wrong answer; the correct one references a separate line-item table.
- Mentioning price-snapshotting unprompted (why `unit_price_at_booking` is denormalized) is a strong normalization-reasoning signal, directly connecting to [Part I's inventory chapter](../../part-1-foundations/05-inventory-models/README.md) discussion of avoiding live-reference drift.

## Key Takeaways

- ReservationItem models one line of a reservation — category, quantity, and a price snapshot — separate from Reservation itself.
- Price must be denormalized/snapshotted at booking time, not live-referenced, to keep historical reservations accurate.
- Changes to quantity/items are best modeled as remove-and-add, not in-place mutation, for auditability.
- One ReservationItem can correspond to zero, one, or many Allocation records depending on quantity and domain.
- Next: [Allocation](../04-allocation/README.md) covers how ReservationItems become bound to specific resource units.
