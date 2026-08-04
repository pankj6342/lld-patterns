# Hotel Booking

> The canonical deferred-allocation, duration-based (calendar-inventory) case study — the example used throughout Part I and II to motivate Reservation vs. Allocation.

**Depends on:** [Part I — Reservation vs Allocation](../../part-1-foundations/07-reservation-vs-allocation/README.md), [Part I — Inventory Models](../../part-1-foundations/05-inventory-models/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Fungible at booking ("a king room"), identity-specific at check-in (Room 214) |
| Time model | Duration (multi-night stays) |
| Contention | Medium to high, seasonal |
| Allocation timing | Deferred — room number assigned at check-in |
| Cancellation cost | Free above a cutoff, penalized/non-refundable below it |

## Decision framework answers

1. **Resource**: hierarchical — property → room type → room. 2. **Inventory**: calendar-bucket per room type per night. 3. **Availability**: minimum remaining capacity across all nights in the requested range (Part I, Chapter 6). 4. **Inventory changes**: rooms taken offline for maintenance mid-stream (Part II, Chapter 6's `beginMaintenance`). 5. **Hold**: yes, shorter TTL during checkout. 6. **Reservation without allocation**: yes — this is the chapter's headline case. 7. **Allocation timing**: deferred to check-in. 8. **Pricing**: per-night rate, often dynamic by demand/season. 9. **Ticket**: not customer-facing in the airline sense; a booking confirmation email/code suffices. 10. **Fulfillment**: physical check-in. 11. **Cancellation**: tiered by days-before-arrival. 12. **Concurrency**: calendar-bucket atomic decrement (Part I, Chapter 5; Part IV, Chapter 1). 13. **Consistency**: CP for the booking-commit path. 14. **Scaling**: search across many properties/dates is the dominant read load (Part III, Chapter 7).

## Template Method subclass

```java
public class HotelBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return calendarAvailabilityReader.read(request.roomTypeId(), request.window());
        // MIN across all nights in the window — a multi-night stay needs every night free
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return null;  // deferred — no allocation at booking time, by design (Part I Ch. 7)
    }
    protected void issueConfirmation(Reservation hold, Allocation allocation) {
        confirmationService.sendBookingConfirmation(hold.id());  // no physical ticket needed
    }
}

// Separate flow, triggered at check-in, not part of the booking template at all:
public class CheckInAllocationHandler {
    public void onCheckIn(ReservationId reservationId) {
        List<ResourceId> freeRooms = roomPool.findFree(reservationId.roomTypeId(), today());
        ResourceId assigned = schedulingPolicy.selectUnit(freeRooms, /* item */ null).orElseThrow();
        Allocation.bind(reservationId, assigned, /* window */ null);
    }
}
```

## Data model

```mermaid
erDiagram
    PROPERTY ||--o{ ROOM_TYPE : offers
    ROOM_TYPE ||--o{ ROOM : "has physical units"
    ROOM_TYPE ||--o{ INVENTORY_BUCKET : "tracked per night"
    RESERVATION ||--o| ALLOCATION : "bound at check-in (nullable until then)"
```

```sql
CREATE TABLE inventory_buckets (
    room_type_id UUID NOT NULL, bucket_date DATE NOT NULL,
    total_capacity INT NOT NULL, committed_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (room_type_id, bucket_date), CHECK (committed_count <= total_capacity)
);
```

Booking a 3-night stay requires atomically committing 3 bucket rows — handled either as one DB transaction touching all 3 rows, or, at higher scale, via a saga (Part IV, Chapter 5) if buckets are sharded across nodes.

## Sequence

```mermaid
sequenceDiagram
    participant C as Customer
    participant Res as Reservation Service
    participant Inv as Inventory
    participant FrontDesk as Check-in Desk

    C->>Res: book King Room, Jun 1-3
    Res->>Inv: commit capacity for Jun1, Jun2 (both nights, one transaction)
    Res-->>C: booking confirmed, no room number yet
    Note over C,FrontDesk: weeks later
    C->>FrontDesk: check in
    FrontDesk->>Res: trigger allocation
    Res-->>C: Room 214 assigned
```

## API

```
GET  /v1/availability?roomType=&checkIn=&checkOut=
POST /v1/reservations         { roomTypeId, checkIn, checkOut }
POST /v1/reservations/{id}/check-in
```

## Concurrency and scaling notes

The multi-night atomic commit is this domain's specific concurrency challenge, beyond the single-bucket case already covered in Part I/IV — either keep all nights' buckets in one database/shard per room type (simplest), or use a saga if sharded by date. Search (Part III, Chapter 7) dominates read load: "available king rooms in Paris, these dates, under $200" is exactly the multi-filter query pattern that chapter built a denormalized index for.

## Key Takeaways

- Hotel booking is this book's primary example of deferred allocation — Reservation commits inventory at booking time; Allocation (room number) happens at check-in via the scheduling machinery from Part III.
- Multi-night stays require atomic multi-bucket commits, a small but real extension of the single-bucket pattern from Part I/IV.
- Next: [Parking Lot](../04-parking-lot/README.md) is a simpler, typically lower-contention fungible/duration case.
