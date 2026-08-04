# Restaurant Reservations

> A system where the resource pool (tables) is heterogeneous by size, and reservations compete with unscheduled walk-ins for the same physical inventory.

**Depends on:** [Parking Lot](../04-parking-lot/README.md), [Part III — Scheduling](../../part-3-architecture/05-scheduling/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Fungible within a table-size bucket ("a table for 4"), identity-specific once seated |
| Time model | Duration, but with soft/estimated end times (parties overrun) |
| Contention | Medium-high at peak hours |
| Allocation timing | Deferred, resolved at arrival |
| Cancellation cost | Usually free, sometimes a no-show fee for premium bookings |

## What's different from prior case studies

Two wrinkles not yet seen: **heterogeneous resource sizing** (a party of 4 can't be seated at a 2-top; a party of 2 *can* be seated at a 4-top, wasting capacity) and **walk-in competition** — unlike a hotel room, tables are also claimed by parties who never made a reservation at all, competing for the same physical inventory in real time. This makes the "inventory" for a table-size category not a simple count, but a live availability estimate influenced by both scheduled reservations and current walk-in occupancy plus estimated turn times.

The scheduling problem (Part III, Chapter 5) here is genuinely a scoring problem, not first-fit: assigning a party of 3 to a 4-top instead of holding the 4-top for a future reservation of exactly 4 is a real optimization tradeoff restaurants make constantly, usually via staff judgment rather than a hard algorithm — but the filter-score-bind shape still applies, with "score" incorporating party-size-fit and upcoming-reservation risk.

## Template Method subclass

```java
public class RestaurantBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return tableAvailabilityEstimator.estimate(request.partySize(), request.window());
        // estimate, not exact count — depends on current occupancy + estimated turn times
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return null;  // resolved at arrival by the host-stand scheduling pass
    }
    protected PaymentResult collectPayment(Reservation hold) {
        return depositRequired(hold) ? super.collectPayment(hold) : PaymentResult.notRequired();
        // most reservations require no upfront payment — override the template default
    }
}
```

Overriding `collectPayment` here is a direct, concrete instance of [Part V, Chapter 10](../../part-5-design-patterns/10-template-method-pattern/README.md)'s "methods with a default implementation that subclasses may override" — most domains use the default charge-on-hold behavior; restaurants typically don't, except for premium/deposit-required bookings.

## Data model

```sql
CREATE TABLE tables (id UUID PRIMARY KEY, restaurant_id UUID NOT NULL, seats INT NOT NULL);

CREATE TABLE seatings (
    id UUID PRIMARY KEY, table_id UUID REFERENCES tables(id),
    reservation_id UUID,      -- nullable: walk-ins have no reservation
    party_size INT NOT NULL,
    seated_at TIMESTAMPTZ NOT NULL,
    estimated_end_at TIMESTAMPTZ NOT NULL,
    actual_end_at TIMESTAMPTZ
);
```

`reservation_id` being nullable is the schema-level encoding of walk-in competition — `seatings` is the true unit-ledger of table occupancy, and it's populated by both reservation-driven and walk-in-driven paths equally.

## Sequence

```mermaid
sequenceDiagram
    participant Host as Host Stand
    participant Sched as Table Scheduler
    participant Seat as Seatings

    Host->>Sched: party of 4 arrives (reservation or walk-in)
    Sched->>Seat: find free tables, seats >= 4, filter by estimated turn time
    Sched->>Sched: score by best-fit (minimize wasted seats)
    Sched->>Seat: INSERT seating record
    Sched-->>Host: Table 12
```

## API

```
POST /v1/reservations   { restaurantId, partySize, window }
POST /v1/restaurants/{id}/walk-ins   { partySize }
```

## Concurrency and scaling notes

The host-stand scheduling decision is typically made by a human assisted by a live dashboard, not a fully automated commit — but the underlying data model still needs the same atomic, guarded seating-insert discipline as any other allocation (Part IV, Chapter 1), since multiple host-stand terminals could otherwise seat two parties at the same table simultaneously. Estimated-end-time-based availability is inherently approximate — this domain accepts a higher tolerance for occasional overbooking-by-time-estimate than, say, a flight, precisely because the "penalty" (a short wait) is much lower than a denied boarding.

## Key Takeaways

- Restaurant reservations introduce heterogeneous resource sizing (party-size-to-table-size fit) and walk-in competition, both new wrinkles not present in earlier case studies.
- The `collectPayment` override demonstrates Part V's Template Method default-override mechanism concretely — most domains don't need premium/deposit payment upfront.
- Availability here is a genuine estimate (occupancy + turn-time projection), not an exact count — a domain where looser consistency is an accepted tradeoff given the low cost of being wrong.
- Next: [Hospital and Doctor Appointments](../06-hospital-and-doctor-appointments/README.md) covers a system with much higher cancellation/reschedule sensitivity and multi-resource coordination (doctor + room + equipment).
