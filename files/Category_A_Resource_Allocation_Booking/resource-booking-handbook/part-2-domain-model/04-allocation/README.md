# Allocation

> The entity that binds a Reservation to a specific, physical resource unit — modeled as its own aggregate, deliberately outside Reservation's transaction boundary.

**Depends on:** [Reservation Item](../03-reservation-item/README.md), [Part I — Reservation vs Allocation](../../part-1-foundations/07-reservation-vs-allocation/README.md)
**Used by:** [Resource](../06-resource/README.md), [Ticket](../08-ticket/README.md), [Part IV — Concurrency and Double Booking](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md)

## Core Idea

Allocation records the binding between a `ReservationItem` and one specific `Resource` unit. It is its own aggregate — not a field on Reservation — specifically so that the moment of binding can be deferred, retried, reassigned, or performed by a completely different service (a scheduler, a check-in system) without touching Reservation at all.

## Responsibilities

Allocation owns: which specific unit was assigned, when, and by what mechanism (immediate customer selection vs. deferred system assignment). It is the entity most directly responsible for preventing double-booking — two Allocations must never point at the same unit for overlapping time windows, which is the concern [Part IV](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md) is entirely dedicated to solving correctly under concurrency.

## Fields

| Field | Type | Notes |
|---|---|---|
| `id` | `AllocationId` | |
| `reservationItemId` | `ReservationItemId` | What this allocation fulfills |
| `unitId` | `ResourceId` | The specific Resource unit bound |
| `status` | `AllocationStatus` | `PENDING`, `CONFIRMED`, `RELEASED` |
| `allocatedAt` | `Instant` | |
| `allocationWindow` | `TimeWindow` | The specific interval this unit is committed for |

## Relationships

```mermaid
erDiagram
    RESERVATION_ITEM ||--o{ ALLOCATION : "fulfilled by"
    ALLOCATION }o--|| RESOURCE : "binds to specific unit"
```

## Model / Design

```java
public class Allocation {
    private final AllocationId id;
    private final ReservationItemId reservationItemId;
    private final ResourceId unitId;
    private AllocationStatus status;
    private final TimeWindow allocationWindow;

    public static Allocation bind(ReservationItemId itemId, ResourceId unitId, TimeWindow window) {
        // Precondition: caller has already verified, under proper concurrency
        // control (Part IV Ch. 1-2), that unitId is free for `window`.
        Allocation a = new Allocation(AllocationId.generate(), itemId, unitId, window);
        a.status = AllocationStatus.CONFIRMED;
        return a;
    }

    public void release() {
        this.status = AllocationStatus.RELEASED;
        // domain event: UnitReleased — Inventory/Availability context reacts to this
    }
}
```

The comment on `bind()` matters more than the code: Allocation's constructor is trivial, but it must never be called without the caller having already gone through the concurrency-safe availability check. Allocation is the *record* of a successful bind, not the mechanism that guarantees exclusivity — that mechanism is locking (Part IV, Chapter 2), invoked before this object is constructed.

### Immediate vs deferred allocation, in code

```java
public interface AllocationStrategy {
    Allocation allocate(ReservationItem item);
}

public class ImmediateAllocationStrategy implements AllocationStrategy {
    // customer selected the exact unit (e.g., seat 4B) at reservation time
    public Allocation allocate(ReservationItem item) { /* bind now */ return null; }
}

public class DeferredAllocationStrategy implements AllocationStrategy {
    // reservation only names a category; a specific unit is chosen later
    // (e.g., at check-in) by whatever policy the resource pool uses
    public Allocation allocate(ReservationItem item) { /* pick from free pool */ return null; }
}
```

This is the Strategy pattern applied directly to the Part I, Chapter 7 decision — full pattern treatment in [Part V, Chapter 1](../../part-5-design-patterns/01-strategy-pattern/README.md).

## Database

```sql
CREATE TABLE allocations (
    id                   UUID PRIMARY KEY,
    reservation_item_id  UUID NOT NULL REFERENCES reservation_items(id),
    unit_id              UUID NOT NULL REFERENCES resources(id),
    status               VARCHAR(16) NOT NULL DEFAULT 'CONFIRMED',
    allocated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    window_start         TIMESTAMPTZ NOT NULL,
    window_end           TIMESTAMPTZ NOT NULL,

    -- the constraint that actually prevents double-booking at the DB level:
    CONSTRAINT no_overlap EXCLUDE USING gist (
        unit_id WITH =,
        tstzrange(window_start, window_end) WITH &&
    ) WHERE (status = 'CONFIRMED')
);

CREATE INDEX idx_allocations_unit ON allocations(unit_id);
```

The `EXCLUDE USING gist` constraint is a PostgreSQL exclusion constraint: it makes it *physically impossible* at the database level for two `CONFIRMED` allocations on the same `unit_id` to have overlapping time ranges, regardless of what application-level race condition might otherwise let through. This is the single strongest defense against double-booking discussed so far in the book, and it's revisited as the anchor technique in [Part IV, Chapter 1](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).

## Common Mistakes

- **Relying solely on application-level checks** ("query then insert") without a DB-level constraint as backstop — works until concurrent requests race past the application check simultaneously.
- **Allocating without first securing a Hold or authoritative availability check** — Allocation should be the *confirmation* of an already-verified claim, not the mechanism that discovers availability.
- **Modeling Allocation as a column on Reservation** — as discussed in Chapter 1, this forecloses deferred allocation and makes reassignment (e.g., moving a guest to a different room) require mutating the Reservation aggregate instead of just replacing an Allocation record.

## Tradeoffs

| Decision | Application-level check only | DB exclusion constraint backstop |
|---|---|---|
| Correctness under high concurrency | Vulnerable to race conditions without additional locking | Guaranteed correct regardless of application bugs |
| Portability | Works on any DB | PostgreSQL-specific (`EXCLUDE USING gist`); other DBs need equivalent mechanisms or application-level locking |

## Interview Angle

- Naming the PostgreSQL exclusion constraint (or an equivalent mechanism) unprompted, as a defense-in-depth measure beneath application logic, is one of the highest-signal details in this entire book for demonstrating real production experience.
- "What stops two allocations to the same seat from both succeeding?" — weak answers describe only application-level locking; strong answers describe layered defense: authoritative availability check, then a DB constraint as the final guarantee.

## Key Takeaways

- Allocation binds a ReservationItem to a specific Resource unit; it's a separate aggregate so binding can be deferred, retried, or reassigned independently of Reservation.
- Allocation's constructor should be called only after a concurrency-safe availability check — it records a successful bind, it doesn't perform the exclusivity check itself.
- A PostgreSQL exclusion constraint (`EXCLUDE USING gist`) on `(unit_id, time_range)` is the strongest, DB-enforced defense against double-booking, and should back up application-level checks, not replace careful application logic entirely.
- Immediate vs. deferred allocation timing maps directly onto the Strategy pattern.
- Next: [Inventory](../05-inventory/README.md) covers the entity tracking aggregate capacity that Allocation draws down from.
