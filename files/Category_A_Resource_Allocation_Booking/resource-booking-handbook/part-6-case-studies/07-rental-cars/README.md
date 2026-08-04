# Rental Cars

> Duration-based, deferred-to-identity-specific-at-pickup, with a location-transfer wrinkle: inventory isn't just time-scoped, it's location-scoped and vehicles move between locations.

**Depends on:** [Hotel Booking](../03-hotel-booking/README.md), [Part IV — Inventory Synchronization](../../part-4-distributed-systems/07-inventory-synchronization/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Fungible at booking ("a mid-size sedan"), identity-specific at pickup (specific plate) |
| Time model | Duration |
| Contention | Medium, seasonal/location-dependent spikes |
| Allocation timing | Deferred to pickup |
| Cancellation cost | Usually free above a cutoff |

## What's different: location as an inventory dimension

A rental car's availability depends not just on category and date range but on **pickup location**, and vehicles physically relocate between locations (one-way rentals, fleet rebalancing) — meaning inventory isn't just `(category, date)` as in hotel booking, but `(category, date, location)`, and the location dimension changes over time in ways the system must track explicitly, not just infer. A car returned at a different location than it was picked up from must be reflected in that location's inventory promptly, or that location will appear to have capacity it doesn't physically have — this is a direct instance of [Part IV, Chapter 7's inventory synchronization](../../part-4-distributed-systems/07-inventory-synchronization/README.md) problem, with vehicle-relocation events as the specific trigger requiring propagation.

```mermaid
flowchart LR
    Pickup["Location A: -1 available"] -->|vehicle driven cross-country| Return["Location B: +1 available (after return event processed)"]
```

## Template Method subclass

```java
public class RentalCarBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return fleetAvailabilityReader.read(request.vehicleCategoryId(), request.pickupLocationId(), request.window());
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return null;  // deferred to pickup counter, exactly like hotel check-in
    }
}

public class PickupAllocationHandler {
    public void onPickup(ReservationId reservationId) {
        List<ResourceId> availableAtLocation = fleetPool.findFree(reservationId.categoryId(), reservationId.pickupLocationId());
        Allocation.bind(reservationId, schedulingPolicy.selectUnit(availableAtLocation, null).orElseThrow(), null);
    }
}

public class ReturnHandler {
    public void onReturn(AllocationId allocationId, ResourceLocationId returnLocationId) {
        Allocation released = allocationRepository.release(allocationId);
        fleetPool.relocate(released.unitId(), returnLocationId);  // triggers inventory sync at the new location
    }
}
```

## Data model

```sql
CREATE TABLE vehicles (id UUID PRIMARY KEY, category_id UUID NOT NULL, current_location_id UUID NOT NULL);

CREATE TABLE fleet_inventory_buckets (
    category_id UUID NOT NULL, location_id UUID NOT NULL, bucket_date DATE NOT NULL,
    total_capacity INT NOT NULL, committed_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (category_id, location_id, bucket_date)
);
```

The extra `location_id` column in the primary key, compared to hotel's `(room_type_id, bucket_date)`, is the entire schema-level consequence of this domain's location dimension — a small, precise change rather than a structurally different model.

## Sequence — one-way rental with relocation

```mermaid
sequenceDiagram
    participant C as Customer
    participant PickupCounter
    participant ReturnCounter
    participant Fleet as Fleet Inventory

    C->>PickupCounter: pick up car at Location A
    PickupCounter->>Fleet: decrement Location A inventory, bind vehicle
    Note over C: drives to Location B
    C->>ReturnCounter: return car at Location B
    ReturnCounter->>Fleet: release allocation, relocate vehicle to Location B
    Fleet->>Fleet: Location B inventory now reflects the returned vehicle
```

## API

```
GET  /v1/availability?category=&location=&pickupDate=&returnDate=
POST /v1/reservations   { categoryId, pickupLocationId, window }
POST /v1/reservations/{id}/pickup
POST /v1/reservations/{id}/return   { returnLocationId }
```

## Concurrency and scaling notes

The relocation-triggered inventory update at the return location is the domain-specific instance of Chapter 7's synchronization problem — a return event must reliably (Part IV, Chapter 8's idempotency) update that location's inventory, or a popular one-way-rental route will systematically under-report availability at the destination. Fleet rebalancing (proactively moving vehicles between locations to correct anticipated imbalances) is an operational optimization layered on top of this same inventory model, not a different one.

## Key Takeaways

- Rental cars extend the hotel-booking model with a location dimension in inventory, and location changes dynamically via pickup/return events.
- Vehicle relocation is a concrete instance of Part IV's inventory synchronization problem — a return event's propagation to the new location's inventory must be reliable and idempotent.
- Next: [Library Book Lending](../08-library-book-lending/README.md) covers a low-stakes, low-contention system useful for showing where most of this book's heavyweight machinery is deliberately unnecessary.
