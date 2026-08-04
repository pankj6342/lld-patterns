# Entities, Aggregates, Relationships

> Part I gave you vocabulary. This chapter turns it into an actual object model — what's an entity, what's an aggregate root, and where are the transactional boundaries?

**Depends on:** [Part I — Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md), [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)
**Used by:** every other Part II chapter; [Part III Chapter 2 (DDD)](../../part-3-architecture/02-hexagonal-architecture-and-ddd/README.md)

## Core Idea

An **aggregate** is a cluster of entities that must change together, consistently, inside one transaction — and exactly one entity in that cluster (the **aggregate root**) is the only object other code is allowed to reference directly. In a booking system, Reservation is the aggregate root that most other entities cluster around; getting the aggregate boundaries right determines what can be updated atomically versus what requires eventual consistency across a boundary (Part IV).

## Concept

### Why aggregates, not just entities

An entity is anything with identity and a lifecycle (Reservation, Allocation, Invoice). But entities relate to each other, and if every relationship allowed arbitrary cross-entity direct mutation, nothing would guarantee consistency. The aggregate pattern (from Domain-Driven Design) says: group entities that must be consistent *with each other* at all times, designate one as the root, and force all external access through the root. Everything inside the aggregate can be modified freely by the root in a single transaction; everything outside must go through an explicit operation on the root, or must accept eventual consistency via events.

### The Reservation aggregate

```mermaid
classDiagram
    class Reservation {
        +ReservationId id
        +ReservationStatus status
        +CustomerId customerId
        +TimeWindow window
        +addItem(item)
        +cancel(reason)
        +confirm()
    }
    class ReservationItem {
        +ReservationItemId id
        +ResourceCategoryId categoryId
        +int quantity
        +Money unitPrice
    }
    Reservation "1" *-- "many" ReservationItem : aggregate root owns
```

`ReservationItem` (covered in [Chapter 3](../03-reservation-item/README.md)) lives entirely inside the Reservation aggregate — a multi-item booking (e.g., 3 different seat categories in one purchase, or a room + an addon) is modified only through `Reservation`, never by loading a `ReservationItem` independently and saving it back.

### What sits outside the Reservation aggregate, and why

Allocation, Inventory, Payment, and Invoice are **separate aggregates**, referenced from Reservation only by ID, not by object reference:

```mermaid
classDiagram
    class Reservation {
        +ReservationId id
        +AllocationId allocationId
        +InvoiceId invoiceId
    }
    class Allocation {
        +AllocationId id
        +ReservationId reservationId
        +ResourceId unitId
    }
    class Invoice {
        +InvoiceId id
        +ReservationId reservationId
    }
    Reservation ..> Allocation : references by ID
    Reservation ..> Invoice : references by ID
```

This is a direct consequence of [Reservation vs Allocation](../../part-1-foundations/07-reservation-vs-allocation/README.md): if Allocation can happen later, and by a different service (Chapter 4; Part III's boundaries), it cannot live inside the same transactional aggregate as Reservation — the two must be independently transactable. The same logic applies to Payment/Invoice: a payment failure must not roll back the fact that a reservation attempt was recorded, and payment retries need to happen without re-touching reservation state.

### The rule for drawing aggregate boundaries

Two entities belong in the same aggregate only if there is a genuine invariant that must hold true atomically between them. Reservation and ReservationItem qualify: the total price and item list must never be observed in a partially-updated state. Reservation and Allocation do not qualify: it is a perfectly valid, observable state for a Reservation to exist with no Allocation yet (deferred allocation, Chapter 7 of Part I) — there's no invariant requiring them to change together, only an eventual-consistency requirement that an Allocation, once it exists, correctly reference its Reservation.

Getting this wrong in the "too large" direction (stuffing Allocation, Payment, and Invoice into the Reservation aggregate) is the more common mistake, and it's the direct cause of the giant, slow, deadlock-prone "God transaction" anti-pattern where booking a resource somehow requires locking rows across five unrelated tables.

## Model / Design

```java
public class Reservation {
    private final ReservationId id;
    private final CustomerId customerId;
    private final List<ReservationItem> items = new ArrayList<>();
    private ReservationStatus status;
    private AllocationId allocationId;   // reference only, not owned
    private InvoiceId invoiceId;         // reference only, not owned

    public void addItem(ResourceCategoryId categoryId, int quantity, Money unitPrice) {
        if (status != ReservationStatus.HELD) {
            throw new IllegalStateException("Cannot modify items after hold expires");
        }
        items.add(new ReservationItem(ReservationItemId.generate(), categoryId, quantity, unitPrice));
    }

    public Money totalPrice() {
        return items.stream().map(ReservationItem::subtotal).reduce(Money.ZERO, Money::add);
    }

    // Allocation and Invoice are never mutated here directly —
    // only referenced. Their own services own their own transactions.
}
```

## Database

Aggregate boundaries map to transaction boundaries, not necessarily to a single table — but foreign keys should visually confirm which tables are "inside" an aggregate (owned, cascade-deleted with the root) versus "outside" (referenced, independent lifecycle):

```sql
CREATE TABLE reservations (
    id            UUID PRIMARY KEY,
    customer_id   UUID NOT NULL,
    status        VARCHAR(32) NOT NULL,
    window_start  TIMESTAMPTZ NOT NULL,
    window_end    TIMESTAMPTZ NOT NULL,
    allocation_id UUID,             -- nullable, reference only, no FK cascade
    invoice_id    UUID,             -- nullable, reference only, no FK cascade
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE reservation_items (
    id             UUID PRIMARY KEY,
    reservation_id UUID NOT NULL REFERENCES reservations(id) ON DELETE CASCADE,
    category_id    UUID NOT NULL,
    quantity       INT NOT NULL,
    unit_price     NUMERIC(12,2) NOT NULL
);
```

`ON DELETE CASCADE` on `reservation_items` encodes "owned by the aggregate root" at the schema level. The absence of a cascade FK on `allocation_id`/`invoice_id` encodes "independent lifecycle, reference only."

## Tradeoffs

| Aggregate design | Pros | Cons |
|---|---|---|
| Large aggregate (Reservation + Allocation + Payment in one) | Fewer moving parts for simple systems | God-transaction risk; can't scale/deploy independently; blocks deferred allocation |
| Small aggregates + ID references + events | Independent scaling, matches domain boundaries (Part I Ch. 8) | Requires eventual consistency handling (Part IV) for cross-aggregate invariants |

## Interview Angle

- "Would Reservation and Payment be in the same transaction?" is a direct aggregate-boundary question. The strong answer is no — payment failure/retry must not threaten the reservation record, and this is typically handled with a saga (Part IV, Chapter 5), not a single ACID transaction.
- Drawing the aggregate diagram (solid ownership lines vs dashed ID-reference lines) on a whiteboard is one of the fastest ways to demonstrate DDD fluency in an interview.
- A common weak answer: putting everything in one aggregate "for simplicity" without acknowledging the God-transaction cost — acceptable for a toy system, but call it out as a conscious simplification.

## Key Takeaways

- An aggregate is a consistency boundary: entities inside it change together, atomically; entities outside are referenced by ID and coordinate via events or explicit calls.
- Reservation + ReservationItem form the core aggregate; Allocation, Payment, and Invoice are deliberately separate aggregates because no atomic invariant requires them to change with Reservation.
- The `ON DELETE CASCADE` / no-cascade distinction in schema design is a concrete tell for whether a relationship is "owned" or "referenced."
- Getting aggregate boundaries too large causes God-transaction problems; too small causes excessive cross-aggregate coordination — Part I's domain boundaries (Chapter 8) are the guide.
- Next: [Reservation](../02-reservation/README.md) details the aggregate root itself.
