# Parking Lot

> A simpler fungible/duration system — useful specifically for showing what gets to be simple when contention is low and allocation is trivially deferred.

**Depends on:** [Hotel Booking](../03-hotel-booking/README.md), [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Fungible (any spot in the general lot) or identity-specific (reserved/assigned spot) |
| Time model | Duration, often open-ended (entry/exit-based, not pre-booked window) |
| Contention | Low to medium, spikes at events/holidays |
| Allocation timing | Deferred, often never explicit — physical entry is the allocation |
| Cancellation cost | Usually free; many parking systems have no pre-booking at all |

## What's different from Hotel Booking

Many real parking systems don't have an explicit Reservation step at all for drive-up lots — a car simply enters if a spot is available, and "availability" is a live gate-counter (Part I, Chapter 5's counter-based model), the simplest inventory model in the book. Pre-booked parking (airport lots, event parking) reintroduces a Reservation step, but even then, allocation is frequently never made explicit — the customer parks in *any* free spot, and the system never needs to know or care which physical spot was used, unlike a hotel room number. This makes parking lot a useful counterexample to hotel booking: it shows a duration-based system that doesn't need calendar-bucket inventory at all when bookings aren't pre-scheduled — a live in/out counter suffices.

For pre-booked event parking with a specific arrival window, the model reverts to hotel-booking's calendar-bucket shape, just with coarser granularity (per lot, not per individual spot).

## Template Method subclass (pre-booked variant)

```java
public class ParkingBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return lotAvailabilityReader.read(request.lotId(), request.window());
        // counter-based: total spots - currently committed, no per-spot identity tracked
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return null;  // no specific spot is ever assigned — entry itself is the "allocation"
    }
}
```

## Data model

```sql
CREATE TABLE lots (id UUID PRIMARY KEY, total_spots INT NOT NULL);

-- Drive-up (no pre-booking): live counter, updated on entry/exit sensor events
CREATE TABLE lot_occupancy (
    lot_id UUID PRIMARY KEY REFERENCES lots(id),
    occupied_count INT NOT NULL DEFAULT 0,
    CHECK (occupied_count >= 0)
);

-- Pre-booked (event parking): calendar-bucket, same shape as hotel inventory
CREATE TABLE lot_inventory_buckets (
    lot_id UUID NOT NULL, bucket_date DATE NOT NULL,
    total_capacity INT NOT NULL, committed_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (lot_id, bucket_date), CHECK (committed_count <= total_capacity)
);
```

## Sequence — drive-up model

```mermaid
sequenceDiagram
    participant Car
    participant Gate as Entry Sensor
    participant Occ as Occupancy Counter

    Car->>Gate: arrives
    Gate->>Occ: UPDATE occupied_count = occupied_count + 1 WHERE occupied_count < total_spots
    alt spot available
        Gate-->>Car: barrier opens
    else full
        Gate-->>Car: "LOT FULL" sign
    end
```

This is the simplest possible instance of the guarded atomic update from Part IV, Chapter 1 — no reservation, no hold, no allocation entity at all, just a single guarded counter increment triggered by a physical sensor event rather than an API call.

## API (pre-booked variant only; drive-up has no customer-facing booking API)

```
GET  /v1/lots/{id}/availability?date=
POST /v1/reservations   { lotId, arrivalWindow }
```

## Concurrency and scaling notes

Drive-up lots have effectively no correctness-critical concurrency problem beyond the single guarded counter update — there's no seat/room identity to protect. Pre-booked event parking reintroduces the calendar-bucket concurrency concerns from Chapter 3 (Hotel), at a coarser granularity (per lot rather than per room type), which is usually lower-risk simply because lot capacities are typically far larger than hotel room-type inventories.

## Key Takeaways

- Parking lot is the book's simplest duration-based system: drive-up lots need nothing beyond a single guarded occupancy counter, no Reservation/Allocation entities at all.
- Pre-booked event parking reverts to the hotel-booking calendar-bucket model, just coarser-grained.
- This case study exists specifically to demonstrate that not every domain needs the full entity model from Part II — matching model complexity to actual domain complexity is itself a skill this book has been teaching since the classification framework in Part I.
- Next: [Restaurant Reservations](../05-restaurant-reservations/README.md) covers a system with its own specific wrinkle: table-size matching and walk-in competition with reservations.
