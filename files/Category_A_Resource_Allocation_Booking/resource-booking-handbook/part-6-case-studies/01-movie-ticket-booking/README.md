# Movie Ticket Booking

> The canonical high-contention, identity-specific, immediate-allocation case — and the system this book's concurrency chapters were written with in mind.

**Depends on:** [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Part IV — Concurrency and Double Booking](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md), [Part V — Template Method](../../part-5-design-patterns/10-template-method-pattern/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Identity-specific (customer picks the exact seat) |
| Time model | Instant (single showtime) |
| Contention | High (popular showtimes, opening weekends) |
| Allocation timing | Immediate (seat selection = allocation) |
| Cancellation cost | Usually irreversible close to showtime; often no cancellation at all post-purchase |

## Decision framework answers

1. **Resource**: a seat, nested under screen, nested under venue (Part I, Chapter 4's hierarchy).
2. **Inventory**: unit-ledger — each seat has its own status per showtime.
3. **Availability**: seat map query — which seats have no `CONFIRMED` allocation for this showtime.
4. **Inventory changes**: rarely; a screen might lose a seat to maintenance (broken seat).
5. **Hold required**: yes — short TTL (5-10 minutes) during seat selection and payment.
6. **Reservation without allocation**: no — the customer picks the seat at reservation time, so allocation is immediate.
7. **Allocation timing**: immediate, at seat selection.
8. **Pricing**: per seat-tier (premium/standard), sometimes dynamic by demand.
9. **Ticket required**: yes — QR code scanned at entry.
10. **Fulfillment**: gate scan.
11. **Cancellation**: typically disallowed or heavily restricted post-purchase.
12. **Concurrency**: this is the hard part of the system — see below.
13. **Consistency**: CP for the seat-hold/allocation path (Part IV, Chapter 6).
14. **Scaling**: read-heavy seat-map queries need caching; write path needs the exclusion-constraint defense.

## Template Method subclass

```java
public class MovieBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return seatMapReader.read(request.showtimeId(), request.seatIds());
    }
    protected Reservation createHold(BookingRequest request) {
        return Reservation.createHold(request.customerId(), request.window(), Duration.ofMinutes(8));
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return hold.items().stream()
            .map(item -> Allocation.bind(item.id(), item.selectedSeatId(), hold.window()))
            .reduce((a, b) -> b);  // bind each selected seat; immediate, per Part I Ch. 7
    }
    protected void issueConfirmation(Reservation hold, Allocation allocation) {
        ticketService.issueQrTicket(hold.id());
    }
}
```

## Data model

```mermaid
erDiagram
    SCREEN ||--o{ SEAT : contains
    SCREEN ||--o{ SHOWTIME : schedules
    SEAT ||--o{ ALLOCATION : "bound per showtime"
    SHOWTIME ||--o{ RESERVATION : "booked for"
```

```sql
CREATE TABLE seats (
    id UUID PRIMARY KEY, screen_id UUID NOT NULL, row_label VARCHAR(4), seat_number INT, tier VARCHAR(16)
);
CREATE TABLE showtimes (
    id UUID PRIMARY KEY, screen_id UUID NOT NULL, starts_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE allocations (
    id UUID PRIMARY KEY, seat_id UUID NOT NULL REFERENCES seats(id),
    showtime_id UUID NOT NULL REFERENCES showtimes(id),
    reservation_item_id UUID NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'CONFIRMED',
    UNIQUE (seat_id, showtime_id)   -- the actual double-booking prevention for this domain:
                                     -- one seat, one showtime, one confirmed allocation
);
```

Because a showtime is a fixed point in time rather than an interval, the `EXCLUDE USING gist` range-overlap constraint from Part II, Chapter 4 simplifies to a plain `UNIQUE (seat_id, showtime_id)` constraint — the same defense-in-depth principle, simplified because this domain's time model (Part I, Chapter 3) is instant, not duration.

## Sequence — booking flow

```mermaid
sequenceDiagram
    participant C as Customer
    participant Res as Reservation Service
    participant DB as PostgreSQL
    participant Pay as Payment

    C->>Res: select seats, showtime
    Res->>DB: SELECT seat status (cached read, Part III Ch. 9)
    Res->>C: show hold countdown
    C->>Res: proceed to pay
    Res->>DB: INSERT allocation (UNIQUE constraint enforces exclusivity)
    alt insert succeeds
        Res->>Pay: charge
        Pay-->>Res: success
        Res->>C: ticket issued
    else insert fails (seat taken)
        Res->>C: 409 - seat no longer available, reselect
    end
```

## API

```
POST /v1/showtimes/{id}/holds        { seatIds: [...] }
POST /v1/reservations                { holdId }
POST /v1/reservations/{id}/cancel
```

## Concurrency

The `UNIQUE (seat_id, showtime_id)` constraint on `CONFIRMED` allocations is the authoritative defense (Part IV, Chapter 1). The Hold stage exists specifically because this is a high-contention system (Part I, Chapter 3) — without it, two customers could both reach payment for the same seat before either commits.

## Scaling and failure notes

Seat-map reads for popular showtimes are cached (Part III, Chapter 9) with active invalidation on allocation change, since staleness here is highly visible to users. Hold-expiry sweeping (Part III, Chapter 10) must run frequently (every few seconds) given short TTLs. A gateway crash between payment success and allocation insert is handled by the saga/idempotency machinery from Part IV, Chapters 5 and 8 — the payment's idempotency key prevents a retry from double-charging even if the allocation step is retried independently.

## Key Takeaways

- This is the highest-contention case study in the book — identity-specific, immediate-allocation, instant-time-model — and it directly exercises nearly all of Part IV's concurrency machinery.
- A plain `UNIQUE (seat_id, showtime_id)` constraint suffices instead of a range-overlap exclusion constraint, because showtimes are instants, not intervals.
- Next: [Flight Booking](../02-flight-booking/README.md) covers a similar identity-specific/instant model, but with materially different pricing (fare classes) and cancellation economics.
