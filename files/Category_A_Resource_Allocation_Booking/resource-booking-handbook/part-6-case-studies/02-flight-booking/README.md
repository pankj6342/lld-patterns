# Flight Booking

> Similar to movie booking's identity-specific/instant model, but with overbooking, multi-leg itineraries, and fare-class pricing layered on top.

**Depends on:** [Movie Ticket Booking](../01-movie-ticket-booking/README.md), [Part I — Inventory Models](../../part-1-foundations/05-inventory-models/README.md) (overbooking)

## Classification

| Axis | Value |
|---|---|
| Granularity | Identity-specific (seat) at boarding; fungible (fare class) at booking time |
| Time model | Instant (a flight departs once) |
| Contention | High (popular routes, holiday travel) |
| Allocation timing | Deferred — fare class booked first, specific seat often assigned later |
| Cancellation cost | Penalized, tiered by fare class |

## What's different from Movie Booking

Flights deliberately **overbook** (Part I, Chapter 5) — selling more fare-class seats than physical capacity, betting on no-show rates, with an explicit compensation process (denied boarding compensation, rebooking) when the bet fails. This means Availability (Part I, Chapter 6) for a flight route is computed against an inflated capacity, not the aircraft's actual seat count, and a dedicated overbooking-risk service (outside this book's scope in detail) decides the inflation factor per route/date based on historical no-show data.

Seat assignment is frequently deferred (Part I, Chapter 7): a customer books "Economy, Flight 202" and either self-selects a seat during booking (immediate allocation, identical to movie booking) or is assigned one at check-in (deferred, resolved by the [Scheduling chapter's](../../part-3-architecture/05-scheduling/README.md) filter-score-bind mechanism, scoring by loyalty tier, party grouping, etc.).

Multi-leg itineraries introduce a subtlety Part II's model handles cleanly: a single Reservation has multiple `ReservationItem`s, one per flight leg, each with its own Allocation once seat-assigned — this is exactly the multi-item Reservation from [Part II, Chapter 3](../../part-2-domain-model/03-reservation-item/README.md), with no new modeling needed.

## Template Method subclass

```java
public class FlightBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return fareClassAvailabilityReader.read(request.flightId(), request.fareClass());
        // reads against overbooking-inflated capacity, not physical seat count
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return request.seatSelected()
            ? Allocation.bind(hold.items().get(0).id(), request.selectedSeatId(), hold.window())
            : null;  // deferred — resolved at check-in by the scheduler (Part III Ch. 5)
    }
    protected void scheduleFulfillmentReminders(Reservation hold) {
        reminderScheduler.scheduleCheckInOpensNotification(hold.id(), hold.window().start().minus(Duration.ofHours(24)));
    }
}
```

## Data model

```sql
CREATE TABLE flights (id UUID PRIMARY KEY, route VARCHAR(16), departs_at TIMESTAMPTZ);
CREATE TABLE fare_class_inventory (
    flight_id UUID NOT NULL REFERENCES flights(id),
    fare_class VARCHAR(16) NOT NULL,
    sellable_capacity INT NOT NULL,   -- physical capacity * overbooking factor
    committed_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (flight_id, fare_class),
    CHECK (committed_count <= sellable_capacity)
);
```

`sellable_capacity` being explicitly larger than physical seats, with a comment stating so, is the schema-level acknowledgment that this table's invariant is deliberately looser than the physical constraint — a detail worth calling out rather than leaving implicit.

## Sequence — check-in triggering deferred allocation

```mermaid
sequenceDiagram
    participant C as Customer
    participant CheckIn as Check-in Service
    participant Sched as Seat Scheduler
    participant Alloc as Allocation

    C->>CheckIn: check in for flight
    CheckIn->>Sched: request seat assignment
    Sched->>Sched: filter free seats, score by loyalty tier/grouping
    Sched->>Alloc: bind best-scored seat
    Alloc-->>C: seat assigned
```

## API

```
GET  /v1/flights/{id}/fare-classes/{class}/availability
POST /v1/reservations           { flightId, fareClass, passengers: [...] }
POST /v1/reservations/{id}/check-in
```

## Concurrency and overbooking compensation

The fare-class-level `CHECK` constraint prevents overselling *the sellable capacity*, but by design that sellable capacity can exceed physical seats — meaning "sold out" at the database level does not mean "no risk of denied boarding." The airline's operational compensation process (bumping, rebooking, cash compensation) is the acknowledged, priced-in cost of this strategy, not a bug. Seat assignment contention at check-in (many passengers checking in near the 24-hour window) is handled by the same scheduling-batch-pass machinery as [Part III, Chapter 5](../../part-3-architecture/05-scheduling/README.md).

## Scaling and failure notes

Fare-class availability is a very high read-volume, cache-friendly path (Part III, Chapter 9) — physical seat assignment is comparatively low-volume and can tolerate the batch-scheduling latency. If the check-in scheduler fails to assign a seat before boarding closes, the fallback is manual gate-agent assignment — this is the "scheduling failure" escalation path from Part III, Chapter 5, made concrete.

## Key Takeaways

- Flight booking reuses the movie-booking model almost entirely, with two domain-specific additions: intentional overbooking (inflated sellable capacity) and deferred seat assignment resolved by a scheduling pass at check-in.
- Multi-leg itineraries need no new domain modeling — they're a direct application of Part II's multi-item Reservation.
- Next: [Hotel Booking](../03-hotel-booking/README.md) is the canonical deferred-allocation, duration-based case study.
