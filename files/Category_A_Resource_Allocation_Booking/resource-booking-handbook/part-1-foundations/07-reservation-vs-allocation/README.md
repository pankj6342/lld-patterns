# Reservation vs Allocation

> Why do these two concepts need separate names at all — isn't a reservation just "booking the thing"?

**Depends on:** [Availability](../06-availability/README.md), [Universal Booking Lifecycle](../02-universal-booking-lifecycle/README.md)
**Used by:** [Domain Boundaries](../08-domain-boundaries/README.md), [Part II Chapters 2 and 4](../../part-2-domain-model/02-reservation/README.md), all case studies

## Core Idea

A **Reservation** is a customer's confirmed intent against a *category* of resource ("a king room, June 1-3"; "a mid-size sedan, this weekend"). An **Allocation** is the binding of that intent to one *specific, identifiable unit* ("Room 214"; "the sedan with plate XYZ-123"). They are frequently collapsed into a single step in simple systems and are frequently, deliberately separated in sophisticated ones — and knowing when to separate them is one of the highest-leverage design decisions in this entire domain.

## Concept

### Why the distinction exists at all

If Reservation and Allocation always happened simultaneously, the industry wouldn't need two words for them. They're separated because binding to a specific unit too early **removes scheduling flexibility** that the system could otherwise use to optimize utilization or absorb operational disruptions.

Concretely: a hotel doesn't need to know *which* king room a guest will get when booking three months ahead — it only needs to guarantee that *a* king room will exist for those dates. Deciding the exact room at check-in lets housekeeping and maintenance operate against inventory that is still "soft," i.e. not yet committed to a specific physical unit. If the hotel allocated a specific room at booking time, a burst pipe in room 214 three months later would require an active reallocation process instead of simply handing a different free room to the guest at check-in.

### Where each is bound — two examples

Deferred allocation (hotel):

```mermaid
sequenceDiagram
    participant C as Customer
    participant Res as Reservation Service
    participant Alloc as Allocation Service
    participant Inv as Inventory

    C->>Res: Reserve "King Room", Jun 1-3
    Res->>Inv: Decrement category inventory count
    Res-->>C: Reservation confirmed, no specific room yet
    Note over Res,Alloc: time passes
    C->>Alloc: Check-in
    Alloc->>Inv: Query free rooms in category
    Alloc->>Inv: Bind reservation to Room 214
    Alloc-->>C: Room 214 assigned
```

Immediate allocation (movie seat):

```mermaid
sequenceDiagram
    participant C as Customer
    participant Res as Reservation Service
    participant Alloc as Allocation Service

    C->>Res: Reserve Seat 4B, 7pm showtime
    Res->>Alloc: Bind immediately, same transaction
    Alloc-->>C: Reservation and allocation confirmed together
```

### Can a Reservation exist without an Allocation?

Yes, and this is the crux of the chapter. A Reservation against a fungible category can exist, be paid for, and be fully confirmed while no specific unit has been chosen yet. What matters is that Inventory (Chapter 5) has been decremented — the *commitment of capacity* happened at Reservation time even though the *identity of the unit* is resolved later. Systems that get this wrong either allocate too early (losing flexibility) or fail to decrement inventory at reservation time (allowing overselling, because nothing was actually committed).

The reverse — Allocation without a Reservation — does not really occur in customer-facing booking flows; allocation is always in service of some prior reservation intent. It does occur in purely internal contexts, e.g. a scheduler allocating a background job to a worker node without any customer-facing reservation step — which is why Kubernetes-style schedulers ([Part III, Chapter 5](../../part-3-architecture/05-scheduling/README.md)) are described using Allocation vocabulary but rarely use "Reservation" at all.

### The decision test

Ask: **does the customer, or any downstream process, need the specific unit's identity before the moment of consumption?** If no, defer allocation — it's strictly more flexible and costs only a small amount of "assignment" logic at fulfillment time. If yes (the customer picked seat 4B, or the specific unit has attributes the customer selected on), allocate immediately, because deferring provides no benefit and only adds complexity.

## Model / Design

```java
public class Reservation {
    private final ReservationId id;
    private final ResourceCategoryId categoryId;   // always known
    private AllocationId allocationId;             // nullable until allocation happens
    private ReservationStatus status;

    public boolean isAllocated() { return allocationId != null; }
}

public class Allocation {
    private final AllocationId id;
    private final ReservationId reservationId;
    private final ResourceId specificUnitId;       // the concrete Seat/Room/Car
    private final Instant allocatedAt;
}
```

Keeping `Allocation` as a distinct entity/table (not a column on `Reservation`) is what makes deferred allocation possible — see [Part II, Chapter 4](../../part-2-domain-model/04-allocation/README.md) for the full entity design and why collapsing them causes migration pain later even in systems that start out with immediate allocation.

## Tradeoffs

| Decision | Immediate allocation | Deferred allocation |
|---|---|---|
| Best for | Identity-specific resources, customer selects unit | Fungible categories, system/operations benefit from late binding |
| Flexibility | None — unit is locked in from booking time | High — can reassign units up to fulfillment time |
| Complexity | Lower — one less step | Higher — needs an explicit allocation step/service, and a policy for when it runs |
| Failure handling | Simpler — allocation and reservation fail/succeed together | Must handle "reservation confirmed, allocation still pending" as a valid, expected state |

## Interview Angle

- "Can you have a confirmed booking without knowing the room number?" is a direct probe of this chapter — the answer is yes, and explaining why (operational flexibility) demonstrates real domain understanding versus rote modeling.
- A common design mistake candidates make under time pressure: merging Reservation and Allocation into one entity/table because it's simpler to draw, even when the system (e.g., hotel, rental car) clearly benefits from deferred allocation. Flag this yourself before the interviewer has to ask.
- Good follow-up to raise proactively: "what triggers allocation if it's deferred?" — usually check-in, a nightly batch job, or an on-demand scheduler run; naming this shows you've thought past the happy path.

## Key Takeaways

- Reservation is intent against a category; Allocation is the binding to a specific unit — they are different concerns and, in code, different entities.
- Deferred allocation trades a small amount of fulfillment-time complexity for significant operational flexibility; it's the right default for fungible resources.
- Immediate allocation is correct when the customer must select or care about the specific unit — deferring provides no benefit there.
- A Reservation without an Allocation is a normal, valid state for fungible-category systems; it must still decrement Inventory to prevent overselling.
- Next: [Domain Boundaries](../08-domain-boundaries/README.md) draws the service/module boundaries implied by everything in Part I so far.
